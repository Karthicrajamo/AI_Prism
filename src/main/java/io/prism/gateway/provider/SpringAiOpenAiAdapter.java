package io.prism.gateway.provider;

import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import io.netty.channel.ChannelOption;
import io.prism.gateway.config.GatewayConfig.ProviderSpec;
import io.prism.gateway.config.PrismProperties;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletion;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.Role;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Exceptions;

/**
 * Provider adapter built on Spring AI's {@link OpenAiApi}, the low-level OpenAI-compatible
 * client. It works unchanged against the mock providers, OpenAI, Ollama, vLLM, OpenRouter or
 * any other OpenAI-compatible endpoint.
 *
 * <p>Why the low-level client rather than {@code ChatModel}: a gateway must pass the provider's
 * own token usage, ids and chunk boundaries through untouched, and own retries itself. OpenAiApi
 * gives exact usage numbers, does no hidden retries and exposes the raw chunk stream.
 *
 * <p>Every call has timeouts (connect + per-read) and is bounded by a per-provider connection
 * budget, so a slow or dead provider can never hang a client or exhaust the gateway.
 */
public class SpringAiOpenAiAdapter implements ProviderAdapter {

    private static final Pattern LEADING_STATUS = Pattern.compile("^\\s*(\\d{3})\\b");

    private final ProviderSpec spec;
    private final OpenAiApi api;
    private final Duration readTimeout;
    private final Duration poolTimeout;
    private final Semaphore permits;
    private final ProviderHealth health;

    public SpringAiOpenAiAdapter(ProviderSpec spec, PrismProperties props, ProviderHealth health) {
        this.spec = spec;
        this.readTimeout = spec.readTimeout() != null ? spec.readTimeout() : props.readTimeout();
        this.poolTimeout = props.poolTimeout();
        this.permits = new Semaphore(props.maxUpstreamConnections(), true);
        this.health = health;

        // Blocking client (non-streaming calls): JDK HttpClient with connect + read timeouts.
        java.net.http.HttpClient jdk = java.net.http.HttpClient.newBuilder()
                .connectTimeout(props.connectTimeout())
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(jdk);
        requestFactory.setReadTimeout(readTimeout);

        // Reactive client (streaming): Netty with connect timeout and time-to-first-byte timeout.
        reactor.netty.http.client.HttpClient netty = reactor.netty.http.client.HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) props.connectTimeout().toMillis())
                .responseTimeout(readTimeout);

        this.api = OpenAiApi.builder()
                .baseUrl(spec.baseUrl())              // e.g. http://localhost:9001/v1
                .apiKey(spec.apiKey())
                .completionsPath("/chat/completions")
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                .webClientBuilder(WebClient.builder().clientConnector(new ReactorClientHttpConnector(netty)))
                .responseErrorHandler(new StatusErrorHandler(spec.name()))
                .build();
    }

    @Override
    public String name() {
        return spec.name();
    }

    // ------------------------------------------------------------------ non-streaming
    @Override
    public Completion complete(String model, List<Map<String, Object>> messages, Double temperature) {
        acquire();
        long t0 = System.nanoTime();
        try {
            ChatCompletionRequest request = new ChatCompletionRequest(toMessages(messages), spec.upstreamModel(model), temperature, false);
            ResponseEntity<ChatCompletion> response = api.chatCompletionEntity(request);
            ChatCompletion body = response.getBody();
            if (body == null || body.choices() == null || body.choices().isEmpty()) {
                throw new UpstreamException(spec.name(), UpstreamException.Kind.PROTOCOL, null,
                        spec.name() + " returned an empty completion", false);
            }
            var choice = body.choices().get(0);
            String content = choice.message() == null ? "" : choice.message().content();
            var usage = body.usage();
            health.record(spec.name(), true, t0);
            return new Completion(body.id(), body.created() == null ? System.currentTimeMillis() / 1000 : body.created(),
                    body.model() == null ? model : body.model(), content == null ? "" : content,
                    choice.finishReason() == null ? "stop" : choice.finishReason().name().toLowerCase(),
                    usage == null || usage.promptTokens() == null ? 0 : usage.promptTokens(),
                    usage == null || usage.completionTokens() == null ? 0 : usage.completionTokens());
        } catch (RuntimeException e) {
            health.record(spec.name(), false, t0);
            throw translate(e);
        } finally {
            permits.release();
        }
    }

    // ------------------------------------------------------------------ streaming
    @Override
    public ChunkStream openStream(String model, List<Map<String, Object>> messages, Double temperature) {
        acquire();
        long t0 = System.nanoTime();
        ChatCompletionRequest request = new ChatCompletionRequest(toMessages(messages), spec.upstreamModel(model), temperature, true);
        // timeout() bounds both time-to-first-chunk and every gap between chunks.
        Stream<ChatCompletionChunk> stream;
        Iterator<ChatCompletionChunk> it;
        ChatCompletionChunk first;
        try {
            stream = api.chatCompletionStream(request).timeout(readTimeout).toStream(1);
        } catch (RuntimeException e) {
            permits.release();
            health.record(spec.name(), false, t0);
            throw translate(e);
        }
        try {
            it = stream.iterator();
            if (!it.hasNext()) {
                throw new UpstreamException(spec.name(), UpstreamException.Kind.PROTOCOL, null,
                        spec.name() + " closed the stream before any chunk", false);
            }
            first = it.next();
            health.record(spec.name(), true, t0);
        } catch (RuntimeException e) {
            stream.close();
            permits.release();
            health.record(spec.name(), false, t0);
            throw translate(e);
        }
        return new SpringAiChunkStream(first, it, stream);
    }

    private final class SpringAiChunkStream implements ChunkStream {
        private ChatCompletionChunk pending;
        private final Iterator<ChatCompletionChunk> it;
        private final Stream<ChatCompletionChunk> stream;
        private final AtomicBoolean closed = new AtomicBoolean();

        SpringAiChunkStream(ChatCompletionChunk first, Iterator<ChatCompletionChunk> it,
                            Stream<ChatCompletionChunk> stream) {
            this.pending = first;
            this.it = it;
            this.stream = stream;
        }

        @Override
        public boolean hasNext() {
            if (pending != null) return true;
            try {
                return it.hasNext();
            } catch (RuntimeException e) {
                throw translate(e);
            }
        }

        @Override
        public Chunk next() {
            ChatCompletionChunk c;
            if (pending != null) {
                c = pending;
                pending = null;
            } else {
                try {
                    c = it.next();
                } catch (RuntimeException e) {
                    throw translate(e);
                }
            }
            return toChunk(c);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                stream.close();   // cancels the upstream subscription if the client went away
                permits.release();
            }
        }
    }

    private static Chunk toChunk(ChatCompletionChunk c) {
        String role = null, content = null, finish = null;
        if (c.choices() != null && !c.choices().isEmpty()) {
            var choice = c.choices().get(0);
            if (choice.delta() != null) {
                content = choice.delta().content();
                role = choice.delta().role() == null ? null : choice.delta().role().name().toLowerCase();
            }
            finish = choice.finishReason() == null ? null : choice.finishReason().name().toLowerCase();
        }
        var u = c.usage();
        return new Chunk(c.id(), c.created(), c.model(), role, content, finish,
                u == null ? null : u.promptTokens(), u == null ? null : u.completionTokens());
    }

    // ------------------------------------------------------------------ helpers
    private void acquire() {
        try {
            if (!permits.tryAcquire(poolTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new UpstreamException(spec.name(), UpstreamException.Kind.BUSY, null,
                        spec.name() + " connection budget exhausted", false);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpstreamException(spec.name(), UpstreamException.Kind.BUSY, null, "interrupted", false);
        }
    }

    static List<ChatCompletionMessage> toMessages(List<Map<String, Object>> messages) {
        List<ChatCompletionMessage> out = new ArrayList<>();
        for (Map<String, Object> m : messages) {
            Role role = switch (String.valueOf(m.get("role"))) {
                case "system" -> Role.SYSTEM;
                case "assistant" -> Role.ASSISTANT;
                case "tool" -> Role.TOOL;
                default -> Role.USER;
            };
            Object content = m.get("content");
            out.add(new ChatCompletionMessage(content == null ? "" : content, role));
        }
        return out;
    }

    /** Map any client/transport failure onto the gateway's failover classification. */
    UpstreamException translate(Throwable error) {
        Throwable t = Exceptions.unwrap(error);
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof UpstreamException u) return u;
            if (c instanceof WebClientResponseException w) return UpstreamException.http(spec.name(), w.getStatusCode().value());
            String type = c.getClass().getSimpleName();
            if (c instanceof java.util.concurrent.TimeoutException || c instanceof java.net.http.HttpTimeoutException
                    || c instanceof java.net.SocketTimeoutException || type.contains("Timeout")) {
                return new UpstreamException(spec.name(), UpstreamException.Kind.TIMEOUT, null,
                        spec.name() + " timed out", false);
            }
            if (c instanceof ConnectException || type.contains("Connect")) {
                return new UpstreamException(spec.name(), UpstreamException.Kind.CONNECT, null,
                        spec.name() + " unreachable", false);
            }
            if (c.getCause() == null && c.getMessage() != null) {
                // Spring AI's own transient/non-transient exceptions carry "<status> - <body>"
                Matcher m = LEADING_STATUS.matcher(c.getMessage());
                if (m.find()) return UpstreamException.http(spec.name(), Integer.parseInt(m.group(1)));
            }
        }
        return new UpstreamException(spec.name(), UpstreamException.Kind.PROTOCOL, null,
                spec.name() + " failed: " + t.getClass().getSimpleName(), false);
    }

    /** Turns non-2xx responses into status-classified UpstreamExceptions (instead of Spring AI's defaults). */
    private static final class StatusErrorHandler implements ResponseErrorHandler {
        private final String provider;

        StatusErrorHandler(String provider) {
            this.provider = provider;
        }

        @Override
        public boolean hasError(ClientHttpResponse response) throws java.io.IOException {
            return response.getStatusCode().isError();
        }

        // Both signatures are implemented without @Override so this compiles across Spring 6.1 / 6.2.
        public void handleError(ClientHttpResponse response) throws java.io.IOException {
            throw UpstreamException.http(provider, response.getStatusCode().value());
        }

        public void handleError(URI url, HttpMethod method, ClientHttpResponse response) throws java.io.IOException {
            throw UpstreamException.http(provider, response.getStatusCode().value());
        }
    }
}
