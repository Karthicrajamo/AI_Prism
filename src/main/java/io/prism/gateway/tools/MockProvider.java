package io.prism.gateway.tools;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.CRC32;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Mock OpenAI-compatible LLM provider (Java port of the starter pack's mock_provider.py, same
 * behaviour). JDK only. Run two to simulate a multi-provider setup:
 * <pre>
 *   java -jar target/prism-gateway.jar mock --port 9001 --name alpha
 *   java -jar target/prism-gateway.jar mock --port 9002 --name beta
 * </pre>
 * Endpoints:
 * <pre>
 *   POST /v1/chat/completions   OpenAI-compatible; supports "stream": true
 *   GET  /health                {"status":"ok","name":...}
 *   GET  /admin/config          current failure-injection config
 *   POST /admin/config          {"mode":"ok"|"down"|"rate_limited"}, {"fail_rate":0.5}, {"latency_ms":3000}
 * </pre>
 * Serves {@code <name>-small} and {@code <name>-large}; any other model is a 404. Tokens are
 * approximated as whitespace-separated words; usage is included in both response styles (the
 * streaming one sends it in the final chunk before [DONE]). A -small model refuses prompts
 * containing [refuse]; -large models answer them.
 */
public final class MockProvider {

    private static final String USAGE = "mock --port 9001 --name alpha [--api-key KEY]";

    private static final String[] REPLIES = {
            "Here's a concise answer: %s. In practice, start simple, measure, then iterate.",
            "Short version: %s. The trade-off is latency versus cost, so profile before optimizing.",
            "Good question about %s. The standard approach works for most cases; edge cases need retries and idempotency.",
            "Regarding %s: cache what repeats, stream what is long, and meter everything you pay for.",
    };

    private final String name;
    private final String apiKey;
    // failure-injection config, guarded by "this"
    private String mode = "ok";
    private double failRate = 0;
    private long latencyMs = 0;

    public MockProvider(String name, String apiKey) {
        this.name = name;
        this.apiKey = apiKey;
    }

    public static void main(String[] argv) throws IOException {
        Args a = new Args(argv);
        int port = a.getInt("port", 9001);
        MockProvider mock = new MockProvider(a.get("name", "alpha"), a.get("api-key", null));
        HttpServer server = mock.start(port);
        System.out.printf("Mock provider '%s' on http://localhost:%d%n", mock.name, server.getAddress().getPort());
        System.out.printf("  models: %s-small, %s-large%n", mock.name, mock.name);
        System.out.println("  failure injection: POST /admin/config  e.g. {\"mode\": \"down\"}");
    }

    public HttpServer start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 128);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        return server;
    }

    private synchronized Map<String, Object> config() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", mode);
        m.put("fail_rate", failRate);
        m.put("latency_ms", latencyMs);
        return m;
    }

    private synchronized void update(Map<String, Object> p) {
        if (p.containsKey("mode")) mode = String.valueOf(p.get("mode"));
        if (p.get("fail_rate") instanceof Number n) failRate = n.doubleValue();
        if (p.get("latency_ms") instanceof Number n) latencyMs = n.longValue();
    }

    // ------------------------------------------------------------------ routing
    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            log(ex, method + " " + path);
            if ("GET".equals(method)) {
                if ("/health".equals(path)) sendJson(ex, 200, Map.of("status", "ok", "name", name), null);
                else if ("/admin/config".equals(path)) sendJson(ex, 200, config(), null);
                else error(ex, 404, "Unknown path " + path, "invalid_request_error", null);
                return;
            }
            if (!"POST".equals(method)) {
                error(ex, 405, "Method not allowed", "invalid_request_error", null);
                return;
            }
            Map<String, Object> payload;
            try {
                String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                payload = raw.isBlank() ? Map.of() : Json.parseObject(raw);
            } catch (IllegalArgumentException e) {
                error(ex, 400, "Request body is not valid JSON", "invalid_request_error", null);
                return;
            }
            if ("/admin/config".equals(path)) {
                update(payload);
                sendJson(ex, 200, config(), null);
                return;
            }
            if (!"/v1/chat/completions".equals(path)) {
                error(ex, 404, "Unknown path " + path, "invalid_request_error", null);
                return;
            }
            chat(ex, payload);
        } catch (IOException clientGone) {
            // client disconnected mid-response; not worth a stack trace
        }
    }

    private void chat(HttpExchange ex, Map<String, Object> payload) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth == null || !auth.startsWith("Bearer ") || auth.length() <= 7) {
            error(ex, 401, "Missing bearer token", "authentication_error", null);
            return;
        }
        if (apiKey != null && !auth.equals("Bearer " + apiKey)) {
            error(ex, 401, "Invalid API key", "authentication_error", null);
            return;
        }
        String m;
        double fr;
        long lat;
        synchronized (this) {
            m = mode;
            fr = failRate;
            lat = latencyMs;
        }
        if (lat > 0) sleep(lat);
        if ("down".equals(m)) {
            error(ex, 503, "Provider is down (injected)", "server_error", null);
            return;
        }
        if ("rate_limited".equals(m)) {
            error(ex, 429, "Rate limit exceeded (injected)", "rate_limit_error", Map.of("Retry-After", "5"));
            return;
        }
        if (fr > 0 && ThreadLocalRandom.current().nextDouble() < fr) {
            error(ex, 500, "Internal error (injected)", "server_error", null);
            return;
        }
        String model = String.valueOf(payload.getOrDefault("model", ""));
        if (!model.equals(name + "-small") && !model.equals(name + "-large")) {
            error(ex, 404, "Model '" + model + "' does not exist", "not_found_error", null);
            return;
        }
        if (!(payload.get("messages") instanceof List<?> messages) || messages.isEmpty()) {
            error(ex, 400, "'messages' must be a non-empty list", "invalid_request_error", null);
            return;
        }

        String reply = buildReply(name, model, messages);
        long promptTokens = 0;
        for (Object msg : messages) promptTokens += countTokens(String.valueOf(Json.at(msg, "content")));
        long completionTokens = countTokens(reply);
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", promptTokens + completionTokens);
        String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        long created = System.currentTimeMillis() / 1000;

        if (Boolean.TRUE.equals(payload.get("stream"))) {
            stream(ex, id, created, model, reply, usage);
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("object", "chat.completion");
        body.put("created", created);
        body.put("model", model);
        body.put("choices", List.of(Map.of("index", 0,
                "message", Map.of("role", "assistant", "content", reply), "finish_reason", "stop")));
        body.put("usage", usage);
        sendJson(ex, 200, body, null);
    }

    private void stream(HttpExchange ex, String id, long created, String model, String reply,
                        Map<String, Object> usage) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);   // chunked
        OutputStream out = ex.getResponseBody();
        writeChunk(out, id, created, model, Map.of("role", "assistant", "content", ""), null, null);
        for (String word : reply.split(" ")) {
            writeChunk(out, id, created, model, Map.of("content", word + " "), null, null);
            sleep(20);   // visible token-by-token pacing
        }
        writeChunk(out, id, created, model, Map.of(), "stop", usage);
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void writeChunk(OutputStream out, String id, long created, String model, Map<String, Object> delta,
                                   String finishReason, Map<String, Object> usage) throws IOException {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("object", "chat.completion.chunk");
        data.put("created", created);
        data.put("model", model);
        data.put("choices", List.of(choice));
        if (usage != null) data.put("usage", usage);
        out.write(("data: " + Json.write(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    // ------------------------------------------------------------------ replies
    static long countTokens(String text) {
        String t = text == null ? "" : text.strip();
        return t.isEmpty() ? 1 : Math.max(1, t.split("\\s+").length);
    }

    static String buildReply(String provider, String model, List<?> messages) {
        String lastUser = "your request";
        for (int k = messages.size() - 1; k >= 0; k--) {
            if ("user".equals(Json.at(messages.get(k), "role"))) {
                Object c = Json.at(messages.get(k), "content");
                lastUser = c == null ? "" : String.valueOf(c);
                break;
            }
        }
        if (lastUser.toLowerCase().contains("[refuse]") && model.endsWith("-small")) {
            return "I'm sorry, but I can't help with that.";
        }
        String[] words = lastUser.strip().isEmpty() ? new String[0] : lastUser.strip().split("\\s+");
        String topic = String.join(" ", java.util.Arrays.copyOf(words, Math.min(12, words.length)));
        CRC32 crc = new CRC32();   // deterministic per prompt (same choice as the starter pack mock)
        crc.update(topic.getBytes(StandardCharsets.UTF_8));
        String reply = "[" + provider + ":" + model + "] " + String.format(REPLIES[(int) (crc.getValue() % REPLIES.length)], topic);
        if (model.endsWith("-large")) {
            reply += " A more thorough treatment would cover failure modes, observability, and cost controls in depth.";
        }
        return reply;
    }

    // ------------------------------------------------------------------ io helpers
    private static void error(HttpExchange ex, int status, String message, String type, Map<String, String> headers)
            throws IOException {
        sendJson(ex, status, Map.of("error", Map.of("message", message, "type", type)), headers);
    }

    private static void sendJson(HttpExchange ex, int status, Object body, Map<String, String> headers)
            throws IOException {
        byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        if (headers != null) headers.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void log(HttpExchange ex, String line) {
        System.out.printf("[%s] %s %s%n", name, ex.getRemoteAddress().getAddress().getHostAddress(), line);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
