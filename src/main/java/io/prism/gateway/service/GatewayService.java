package io.prism.gateway.service;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.prism.gateway.config.GatewayConfig;
import io.prism.gateway.config.GatewayConfig.Alias;
import io.prism.gateway.config.GatewayConfig.RetryPolicy;
import io.prism.gateway.provider.ProviderAdapter;
import io.prism.gateway.provider.ProviderAdapter.Chunk;
import io.prism.gateway.provider.ProviderAdapter.ChunkStream;
import io.prism.gateway.provider.ProviderAdapter.Completion;
import io.prism.gateway.provider.ProviderRegistry;
import io.prism.gateway.provider.UpstreamException;
import io.prism.gateway.repository.GatewayRepository;
import io.prism.gateway.repository.GatewayRepository.VirtualKey;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Service;

/**
 * The data plane: POST /v1/chat/completions.
 *
 * <pre>
 * Admission order (cheapest checks first):
 *   1. authenticate virtual key   -> 401 authentication_error
 *   2. validate body              -> 400 invalid_request_error
 *   3. resolve model/alias        -> 404 not_found_error
 *   4. model allowlist            -> 403 model_not_allowed
 *   5. monthly budget             -> 402 budget_exceeded
 *   6. requests per minute        -> 429 rate_limit_exceeded
 *   7. auto routing (model == "auto")
 *   8. semantic cache             -> served at cost 0
 *   9. provider chain: primary with retries + backoff, then fallbacks
 *                                 -> 502 upstream_error if every model fails
 * </pre>
 * Budget is checked before the rate limiter so a request rejected for budget does not use a slot.
 */
@Service
public class GatewayService {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final GatewayConfig cfg;
    private final GatewayRepository store;
    private final ProviderRegistry providers;
    private final SemanticCache cache;
    private final SlidingWindowRateLimiter limiter;
    private final DifficultyRouter router;
    private final CostCalculator costs;
    private final ObjectMapper om;

    public GatewayService(GatewayConfig cfg, GatewayRepository store, ProviderRegistry providers,
                          SemanticCache cache, SlidingWindowRateLimiter limiter, DifficultyRouter router,
                          CostCalculator costs, ObjectMapper om) {
        this.cfg = cfg;
        this.store = store;
        this.providers = providers;
        this.cache = cache;
        this.limiter = limiter;
        this.router = router;
        this.costs = costs;
        this.om = om;
    }

    /** Per-request trace that becomes one request_logs row. */
    private static final class Ctx {
        final String requestId = "req_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final long start = System.nanoTime();
        String virtualKey;
        String requestedModel;
        boolean stream;
        String routeReason;
        int retries;
        boolean fallback;
        String provider;
        String model;
        long upstreamNanos;
        final List<String> errors = new ArrayList<>();

        void note(String s) {
            routeReason = routeReason == null ? s : routeReason + "; " + s;
        }
    }

    private record Step(String model, boolean fallback) {}

    // ======================================================================= entry point
    public void handle(String authorization, String rawBody, HttpServletResponse resp) throws IOException {
        Ctx ctx = new Ctx();

        // 1. auth (the presented secret is never logged)
        String presented = authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                ? authorization.substring(7).strip() : "";
        VirtualKey key = presented.isEmpty() ? null : store.findKey(presented);
        if (key == null || !"active".equals(key.status())) {
            reject(ctx, resp, 401, "authentication_error", "rejected_auth", "Missing or invalid virtual key", null);
            return;
        }
        ctx.virtualKey = key.virtualKey();

        // 2. body
        JsonNode body;
        try {
            body = rawBody == null ? null : om.readTree(rawBody);
        } catch (IOException e) {
            body = null;
        }
        if (body == null || !body.isObject()) {
            reject(ctx, resp, 400, "invalid_request_error", "rejected_invalid", "Request body must be a JSON object", null);
            return;
        }
        ctx.requestedModel = body.path("model").asText("");
        ctx.stream = body.path("stream").asBoolean(false);
        JsonNode msgNode = body.get("messages");
        if (msgNode == null || !msgNode.isArray() || msgNode.isEmpty()) {
            reject(ctx, resp, 400, "invalid_request_error", "rejected_invalid", "'messages' must be a non-empty list", null);
            return;
        }
        if (ctx.requestedModel.isBlank()) {
            reject(ctx, resp, 400, "invalid_request_error", "rejected_invalid", "'model' is required", null);
            return;
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        for (JsonNode m : msgNode) {
            if (!m.isObject()) {
                reject(ctx, resp, 400, "invalid_request_error", "rejected_invalid", "each message must be an object", null);
                return;
            }
            messages.add(om.convertValue(m, MAP));
        }
        Double temperature = body.path("temperature").isNumber() ? body.get("temperature").asDouble() : null;

        // 3. resolve
        String requested = ctx.requestedModel;
        boolean isAlias = cfg.aliases().containsKey(requested) || "auto".equals(requested);
        if (!isAlias && !cfg.pricing().containsKey(requested)) {
            reject(ctx, resp, 404, "not_found_error", "rejected_unknown_model",
                    "Model or alias '" + requested + "' does not exist", null);
            return;
        }

        // 4. allowlist (against what the caller asked for)
        if (!key.modelAllowlist().contains(requested)) {
            reject(ctx, resp, 403, "model_not_allowed", "rejected_allowlist",
                    "Model '" + requested + "' is not allowed for this key (allowed: "
                            + String.join(", ", key.modelAllowlist()) + ")", null);
            return;
        }

        // 5. budget (one indexed row read)
        BigDecimal spent = store.monthSpend(ctx.virtualKey);
        if (spent.compareTo(key.monthlyBudgetUsd()) >= 0) {
            reject(ctx, resp, 402, "budget_exceeded", "rejected_budget",
                    "Monthly budget of $" + CostCalculator.format(key.monthlyBudgetUsd())
                            + " exhausted for this key (spent $" + CostCalculator.format(spent) + ")", null);
            return;
        }

        // 6. rate limit (atomic check-and-record)
        SlidingWindowRateLimiter.Decision d = limiter.tryAcquire(ctx.virtualKey, key.rpm());
        if (!d.admitted()) {
            reject(ctx, resp, 429, "rate_limit_exceeded", "rejected_rate_limit",
                    "Rate limit of " + key.rpm() + " requests/minute exceeded",
                    Map.of("Retry-After", String.valueOf(d.retryAfterSeconds())));
            return;
        }

        // 7. routing
        String aliasName = requested;
        if ("auto".equals(requested)) {
            DifficultyRouter.RouteDecision rd = router.classify(DifficultyRouter.promptForRouting(messages));
            aliasName = rd.tier();
            ctx.note("auto -> " + rd.tier() + "; " + rd.reason());
        }
        List<Step> chain = new ArrayList<>();
        Alias alias = cfg.aliases().get(aliasName);
        if (alias != null) {
            chain.add(new Step(alias.primary(), false));
            alias.fallbacks().forEach(m -> chain.add(new Step(m, true)));
        } else {
            chain.add(new Step(aliasName, false));
        }

        // 8. semantic cache
        boolean cacheOn = key.cacheEnabled();
        CachePolicy.Eligibility el = cacheOn ? CachePolicy.check(messages)
                : new CachePolicy.Eligibility(false, "", "");
        String scope = requested + CachePolicy.systemScope(messages);
        if (el.eligible()) {
            double threshold = key.cacheThreshold() == null ? 0.9 : key.cacheThreshold();
            SemanticCache.Hit hit = cache.lookup(ctx.virtualKey, scope, el.text(), threshold);
            if (hit != null) {
                serveCacheHit(ctx, resp, hit);
                return;
            }
        } else if (cacheOn && !el.reason().isEmpty()) {
            ctx.note("cache bypass: " + el.reason());
        }

        // 9. upstream
        if (ctx.stream) {
            stream(ctx, resp, chain, messages, temperature, el.eligible(), scope, el.text());
        } else {
            complete(ctx, resp, chain, messages, temperature, el.eligible(), scope, el.text());
        }
    }

    // ======================================================================= provider chain
    private <T> T runChain(Ctx ctx, List<Step> chain, BiFunction<ProviderAdapter, String, T> call) {
        RetryPolicy r = cfg.retry();
        for (Step step : chain) {
            var spec = cfg.providerForModel(step.model());
            ProviderAdapter adapter = spec == null ? null : providers.get(spec.name());
            if (adapter == null) {
                ctx.errors.add("no provider for " + step.model());
                continue;
            }
            for (int attempt = 0; attempt < r.maxAttempts(); attempt++) {
                long t0 = System.nanoTime();
                try {
                    T result = call.apply(adapter, step.model());
                    ctx.upstreamNanos += System.nanoTime() - t0;
                    ctx.provider = adapter.name();
                    ctx.model = step.model();
                    ctx.fallback = step.fallback();
                    return result;
                } catch (UpstreamException e) {
                    ctx.upstreamNanos += System.nanoTime() - t0;
                    ctx.errors.add(step.model() + ": " + e.getMessage());
                    if (e.retryable() && attempt < r.maxAttempts() - 1) {
                        ctx.retries++;
                        sleep((long) (r.initialBackoffMs() * Math.pow(r.backoffMultiplier(), attempt)));
                        continue;
                    }
                    break; // down / rate-limited / timeout / retries exhausted -> next model in the chain
                }
            }
        }
        return null;
    }

    private void allFailed(Ctx ctx, HttpServletResponse resp) throws IOException {
        List<String> last = ctx.errors.subList(Math.max(0, ctx.errors.size() - 4), ctx.errors.size());
        reject(ctx, resp, 502, "upstream_error", "upstream_error", "All providers failed: " + String.join("; ", last), null);
    }

    private void noteRetriesAndFailover(Ctx ctx) {
        if (ctx.retries > 0 || ctx.fallback) {
            ctx.note("retries=" + ctx.retries + (ctx.fallback ? ", failover after: " + String.join("; ", ctx.errors) : ""));
        }
    }

    // ======================================================================= non-streaming
    private void complete(Ctx ctx, HttpServletResponse resp, List<Step> chain, List<Map<String, Object>> messages,
                          Double temperature, boolean cacheEligible, String scope, String cacheText) throws IOException {
        Completion c = runChain(ctx, chain, (a, m) -> a.complete(m, messages, temperature));
        if (c == null) {
            allFailed(ctx, resp);
            return;
        }
        BigDecimal cost = costs.cost(ctx.model, c.promptTokens(), c.completionTokens());
        noteRetriesAndFailover(ctx);
        log(ctx, "ok", c.promptTokens(), c.completionTokens(), cost, cacheEligible ? "miss" : null, null);
        store.addUsage(ctx.virtualKey, c.promptTokens(), c.completionTokens(), cost, false);
        String servedBy = ctx.provider + "/" + ctx.model;
        if (cacheEligible && !c.content().isEmpty()) {
            cache.put(ctx.virtualKey, scope, cacheText, cachedJson(c.content(), ctx.model, servedBy));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", c.id());
        out.put("object", "chat.completion");
        out.put("created", c.created());
        out.put("model", c.model());
        out.put("choices", List.of(Map.of("index", 0,
                "message", Map.of("role", "assistant", "content", c.content()),
                "finish_reason", c.finishReason())));
        out.put("usage", Map.of("prompt_tokens", c.promptTokens(), "completion_tokens", c.completionTokens(),
                "total_tokens", c.promptTokens() + c.completionTokens()));
        writeJson(resp, 200, out, prismHeaders(servedBy, "miss", ctx.fallback, CostCalculator.format(cost)));
    }

    // ======================================================================= streaming
    private void stream(Ctx ctx, HttpServletResponse resp, List<Step> chain, List<Map<String, Object>> messages,
                        Double temperature, boolean cacheEligible, String scope, String cacheText) throws IOException {
        // Opening blocks only until the first chunk, so failover still works before any byte is sent.
        ChunkStream upstream = runChain(ctx, chain, (a, m) -> a.openStream(m, messages, temperature));
        if (upstream == null) {
            allFailed(ctx, resp);
            return;
        }
        String servedBy = ctx.provider + "/" + ctx.model;
        resp.setStatus(200);
        resp.setContentType("text/event-stream");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-cache");
        resp.setHeader("X-Accel-Buffering", "no");
        prismHeaders(servedBy, "miss", ctx.fallback, null).forEach(resp::setHeader);

        Integer promptTokens = null, completionTokens = null;
        StringBuilder text = new StringBuilder();
        String status = "ok";
        String error = null;
        OutputStream out = resp.getOutputStream();
        try (upstream) {
            try {
                while (upstream.hasNext()) {
                    Chunk ch = upstream.next();
                    if (ch.content() != null) text.append(ch.content());
                    if (ch.hasUsage()) {
                        promptTokens = ch.promptTokens();
                        completionTokens = ch.completionTokens();
                    }
                    sse(out, resp, chunkJson(ch));          // forward immediately, no buffering
                }
                sseRaw(out, resp, "[DONE]");
            } catch (UpstreamException e) {
                // Mid-stream failure: terminate with an error event. Never splice in another provider.
                status = "upstream_error_midstream";
                error = e.getMessage();
                sse(out, resp, Map.of("error", Map.of("message", "Upstream " + ctx.provider + " failed mid-stream",
                        "type", "upstream_error", "code", "upstream_error")));
                sseRaw(out, resp, "[DONE]");
            }
        } catch (IOException clientGone) {
            status = "client_disconnected";
            error = "client closed the connection";
        } finally {
            int pt = promptTokens == null ? 0 : promptTokens;
            int ct = completionTokens == null ? 0 : completionTokens;
            BigDecimal cost = (promptTokens == null && completionTokens == null) ? BigDecimal.ZERO
                    : costs.cost(ctx.model, pt, ct);
            if (ctx.retries > 0 || ctx.fallback) ctx.note("retries=" + ctx.retries + (ctx.fallback ? ", failover" : ""));
            log(ctx, status, pt, ct, cost, cacheEligible ? "miss" : null, error);
            store.addUsage(ctx.virtualKey, pt, ct, cost, false);
            if ("ok".equals(status) && cacheEligible && !text.isEmpty()) {
                cache.put(ctx.virtualKey, scope, cacheText, cachedJson(text.toString().strip(), ctx.model, servedBy));
            }
        }
    }

    private Map<String, Object> chunkJson(Chunk ch) {
        Map<String, Object> delta = new LinkedHashMap<>();
        if (ch.role() != null) delta.put("role", ch.role());
        if (ch.content() != null) delta.put("content", ch.content());
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", ch.finishReason());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ch.id());
        m.put("object", "chat.completion.chunk");
        m.put("created", ch.created());
        m.put("model", ch.model());
        m.put("choices", List.of(choice));
        if (ch.hasUsage()) {
            int pt = ch.promptTokens() == null ? 0 : ch.promptTokens();
            int ct = ch.completionTokens() == null ? 0 : ch.completionTokens();
            m.put("usage", Map.of("prompt_tokens", pt, "completion_tokens", ct, "total_tokens", pt + ct));
        }
        return m;
    }

    // ======================================================================= cache hit
    private void serveCacheHit(Ctx ctx, HttpServletResponse resp, SemanticCache.Hit hit) throws IOException {
        Map<String, Object> cached = om.readValue(hit.responseJson(), MAP);
        String servedBy = String.valueOf(cached.get("served_by"));
        String content = String.valueOf(cached.get("content"));
        String model = String.valueOf(cached.get("model"));
        ctx.note(String.format("cache hit (similarity %.3f, originally %s)", hit.similarity(), servedBy));
        log(ctx, "cache_hit", 0, 0, BigDecimal.ZERO, "hit", null);
        store.addUsage(ctx.virtualKey, 0, 0, BigDecimal.ZERO, true);
        String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        long created = System.currentTimeMillis() / 1000;
        Map<String, Object> zeroUsage = Map.of("prompt_tokens", 0, "completion_tokens", 0, "total_tokens", 0);

        if (ctx.stream) {
            resp.setStatus(200);
            resp.setContentType("text/event-stream");
            resp.setCharacterEncoding("UTF-8");
            resp.setHeader("Cache-Control", "no-cache");
            prismHeaders("cache:" + servedBy, "hit", false, null).forEach(resp::setHeader);
            OutputStream out = resp.getOutputStream();
            sse(out, resp, chunkJson(new Chunk(id, created, model, "assistant", "", null, null, null)));
            for (String word : content.split(" ")) {
                sse(out, resp, chunkJson(new Chunk(id, created, model, null, word + " ", null, null, null)));
            }
            Map<String, Object> last = chunkJson(new Chunk(id, created, model, null, null, "stop", null, null));
            last.put("usage", zeroUsage);
            sse(out, resp, last);
            sseRaw(out, resp, "[DONE]");
            return;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("object", "chat.completion");
        out.put("created", created);
        out.put("model", model);
        out.put("choices", List.of(Map.of("index", 0,
                "message", Map.of("role", "assistant", "content", content), "finish_reason", "stop")));
        out.put("usage", zeroUsage);   // hits are not billed; usage reflects tokens charged to this request
        writeJson(resp, 200, out, prismHeaders("cache:" + servedBy, "hit", false, "0"));
    }

    private String cachedJson(String content, String model, String servedBy) throws IOException {
        return om.writeValueAsString(Map.of("content", content, "model", model, "served_by", servedBy));
    }

    // ======================================================================= output helpers
    static Map<String, String> prismHeaders(String provider, String cacheStatus, boolean fallback, String cost) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("x-prism-provider", provider);
        h.put("x-prism-cache", cacheStatus);
        h.put("x-prism-fallback", String.valueOf(fallback));
        if (cost != null) h.put("x-prism-cost-usd", cost);
        return h;
    }

    public static Map<String, Object> errorBody(String message, String type) {
        return Map.of("error", Map.of("message", message, "type", type, "code", type));
    }

    private void reject(Ctx ctx, HttpServletResponse resp, int http, String type, String status, String message,
                        Map<String, String> extraHeaders) throws IOException {
        log(ctx, status, 0, 0, BigDecimal.ZERO, null, type);
        Map<String, String> headers = prismHeaders("none", "miss", false, "0");
        if (extraHeaders != null) headers.putAll(extraHeaders);
        writeJson(resp, http, errorBody(message, type), headers);
    }

    private void writeJson(HttpServletResponse resp, int status, Object body, Map<String, String> headers)
            throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        headers.forEach(resp::setHeader);
        byte[] bytes = om.writeValueAsBytes(body);
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
    }

    private void sse(OutputStream out, HttpServletResponse resp, Object payload) throws IOException {
        sseRaw(out, resp, om.writeValueAsString(payload));
    }

    private static void sseRaw(OutputStream out, HttpServletResponse resp, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        resp.flushBuffer();
    }

    private void log(Ctx ctx, String status, int promptTokens, int completionTokens, BigDecimal cost,
                     String cacheStatus, String error) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("request_id", ctx.requestId);
        e.put("virtual_key", ctx.virtualKey);
        e.put("requested_model", ctx.requestedModel);
        e.put("resolved_provider", ctx.provider);
        e.put("resolved_model", ctx.model);
        e.put("status", status);
        e.put("stream", ctx.stream);
        e.put("prompt_tokens", promptTokens);
        e.put("completion_tokens", completionTokens);
        e.put("cost_usd", cost);
        e.put("cache_status", cacheStatus);
        e.put("fallback", ctx.fallback);
        e.put("route_reason", truncate(ctx.routeReason, 2000));
        e.put("retries", ctx.retries);
        e.put("latency_ms", (int) ((System.nanoTime() - ctx.start) / 1_000_000));
        e.put("upstream_ms", ctx.upstreamNanos == 0 ? null : (int) (ctx.upstreamNanos / 1_000_000));
        e.put("error", truncate(error, 1000));
        e.put("created_at", GatewayRepository.nowIso());
        store.insertLog(e);
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
