package io.prism.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full gateway (Spring context, Spring AI adapters, H2) against two in-process fake providers that
 * speak the OpenAI protocol, built on the JDK's own HTTP server, so no network is needed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayIntegrationTest {

    static final ObjectMapper OM = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);   // exact cost comparisons
    static final Map<String, String> MODE = new ConcurrentHashMap<>();   // provider -> ok | down | 429 | fail_once
    static final HttpServer ALPHA = fake("alpha");
    static final HttpServer BETA = fake("beta");

    static final String SEARCH = "prism-sk-search-1a2b3c";
    static final String RESEARCH = "prism-sk-research-4d5e6f";
    static final String FREE = "prism-sk-free-7g8h9i";
    static final String BUDGET = "prism-sk-budget-demo-0j1k2l";

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("prism.provider-base-urls.alpha", () -> "http://localhost:" + ALPHA.getAddress().getPort() + "/v1");
        r.add("prism.provider-base-urls.beta", () -> "http://localhost:" + BETA.getAddress().getPort() + "/v1");
        r.add("spring.datasource.url", () -> "jdbc:h2:mem:prism-it;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        r.add("prism.read-timeout", () -> "1s");
        r.add("prism.start-mocks", () -> "false");
    }

    @AfterAll
    static void stop() {
        ALPHA.stop(0);
        BETA.stop(0);
    }

    @BeforeEach
    void healthy() {
        MODE.put("alpha", "ok");
        MODE.put("beta", "ok");
    }

    // ------------------------------------------------------------------ tests
    @Test
    void headerContractAndCost() throws Exception {
        HttpResponse<String> r = chat(SEARCH, "fast", "What is DNS?", false);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(h(r, "x-prism-provider")).isEqualTo("alpha/alpha-small");
        assertThat(h(r, "x-prism-cache")).isEqualTo("miss");
        assertThat(h(r, "x-prism-fallback")).isEqualTo("false");
        // fake usage: 10 in, 20 out on alpha-small
        assertThat(new BigDecimal(h(r, "x-prism-cost-usd"))).isEqualByComparingTo("0.0000135");
        JsonNode body = OM.readTree(r.body());
        assertThat(body.path("choices").get(0).path("message").path("content").asText()).contains("alpha-small");
        assertThat(body.path("usage").path("total_tokens").asInt()).isEqualTo(30);
    }

    @Test
    void errorTypesAreDistinct() throws Exception {
        assertThat(errType(chat("bogus", "fast", "hi", false))).isEqualTo("authentication_error");
        assertThat(errType(chat(SEARCH, "smart", "hi", false))).isEqualTo("model_not_allowed");
        assertThat(errType(chat(SEARCH, "no-such-model", "hi", false))).isEqualTo("not_found_error");
        assertThat(chat(BUDGET, "fast", "first", false).statusCode()).isEqualTo(200);
        HttpResponse<String> r = chat(BUDGET, "fast", "second", false);
        assertThat(r.statusCode()).isEqualTo(402);
        assertThat(errType(r)).isEqualTo("budget_exceeded");
    }

    @Test
    void rateLimitIsEnforced() throws Exception {
        List<Integer> codes = new ArrayList<>();
        for (int i = 0; i < 12; i++) codes.add(chat(FREE, "fast", "rl " + i, false).statusCode());
        assertThat(codes.stream().filter(c -> c == 200).count()).isLessThanOrEqualTo(10);
        assertThat(codes.stream().filter(c -> c == 429).count()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void failsOverWhenPrimaryIsDownAndRetriesTransientErrors() throws Exception {
        MODE.put("alpha", "down");
        HttpResponse<String> r = chat(RESEARCH, "fast", "failover please", false);
        assertThat(h(r, "x-prism-provider")).isEqualTo("beta/beta-small");
        assertThat(h(r, "x-prism-fallback")).isEqualTo("true");

        MODE.put("alpha", "fail_once");
        r = chat(RESEARCH, "fast", "retry please", false);
        assertThat(h(r, "x-prism-provider")).isEqualTo("alpha/alpha-small");
        assertThat(h(r, "x-prism-fallback")).isEqualTo("false");
        JsonNode log = admin("/admin/logs?key=" + RESEARCH + "&limit=1").path("data").get(0);
        assertThat(log.path("retries").asInt()).isEqualTo(1);

        MODE.put("alpha", "429");
        r = chat(RESEARCH, "fast", "throttled", false);
        assertThat(h(r, "x-prism-provider")).isEqualTo("beta/beta-small");
    }

    @Test
    void allProvidersDownGivesCleanUpstreamError() throws Exception {
        MODE.put("alpha", "down");
        MODE.put("beta", "down");
        HttpResponse<String> r = chat(RESEARCH, "fast", "nobody home", false);
        assertThat(r.statusCode()).isEqualTo(502);
        assertThat(errType(r)).isEqualTo("upstream_error");
        assertThat(r.body()).doesNotContain("mock-key").doesNotContain("localhost");
    }

    @Test
    void streamsChunksAndMetersUsage() throws Exception {
        HttpResponse<String> r = chat(RESEARCH, "fast", "stream it", true);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(h(r, "content-type")).startsWith("text/event-stream");
        assertThat(h(r, "x-prism-provider")).isEqualTo("alpha/alpha-small");
        List<String> lines = r.body().lines().filter(l -> l.startsWith("data:")).toList();
        assertThat(lines.size()).isGreaterThan(3);
        assertThat(lines.get(lines.size() - 1)).isEqualTo("data: [DONE]");
        JsonNode log = admin("/admin/logs?key=" + RESEARCH + "&limit=1").path("data").get(0);
        assertThat(log.path("stream").asBoolean()).isTrue();
        assertThat(log.path("completion_tokens").asInt()).isEqualTo(20);
        assertThat(log.path("cost_usd").decimalValue()).isPositive();
    }

    @Test
    void streamFailsOverBeforeFirstByte() throws Exception {
        MODE.put("alpha", "down");
        HttpResponse<String> r = chat(RESEARCH, "fast", "stream failover", true);
        assertThat(h(r, "x-prism-provider")).isEqualTo("beta/beta-small");
        assertThat(h(r, "x-prism-fallback")).isEqualTo("true");
        assertThat(r.body()).endsWith("data: [DONE]\n\n");
    }

    @Test
    void semanticCacheHitsParaphrasesAndIsolatesTenants() throws Exception {
        chat(SEARCH, "fast", "How do I reset my password on the dashboard?", false);
        HttpResponse<String> r = chat(SEARCH, "fast", "What are the steps to reset my dashboard password?", false);
        assertThat(h(r, "x-prism-cache")).isEqualTo("hit");
        assertThat(h(r, "x-prism-cost-usd")).isEqualTo("0");
        // same prompt, other tenant: must not see search's cache
        r = chat(FREE, "fast", "How do I reset my password on the dashboard?", false);
        assertThat(h(r, "x-prism-cache")).isEqualTo("miss");
        // near-miss intent
        r = chat(SEARCH, "fast", "How do I reset my two-factor authentication on the dashboard?", false);
        assertThat(h(r, "x-prism-cache")).isEqualTo("miss");
    }

    @Test
    void autoRoutesByDifficultyAndLogsTheReason() throws Exception {
        HttpResponse<String> r = chat(RESEARCH, "auto", "Prove that the square root of 2 is irrational.", false);
        assertThat(h(r, "x-prism-provider")).isEqualTo("alpha/alpha-large");
        JsonNode log = admin("/admin/logs?key=" + RESEARCH + "&limit=1").path("data").get(0);
        assertThat(log.path("route_reason").asText()).startsWith("auto -> smart");
    }

    @Test
    void usageApiReconcilesWithCostHeaders() throws Exception {
        BigDecimal before = admin("/admin/usage?key=" + RESEARCH).path("cost_usd").decimalValue();
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = 0; i < 5; i++) sum = sum.add(new BigDecimal(h(chat(RESEARCH, "fast", "n" + i, false), "x-prism-cost-usd")));
        BigDecimal after = admin("/admin/usage?key=" + RESEARCH).path("cost_usd").decimalValue();
        assertThat(after.subtract(before)).isEqualByComparingTo(sum);
    }

    @Test
    void adminRequiresToken() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base() + "/admin/logs")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(401);
    }

    // ------------------------------------------------------------------ helpers
    String base() {
        return "http://localhost:" + port;
    }

    HttpResponse<String> chat(String key, String model, String prompt, boolean stream) throws Exception {
        String body = OM.writeValueAsString(Map.of("model", model, "stream", stream,
                "messages", List.of(Map.of("role", "user", "content", prompt))));
        HttpRequest req = HttpRequest.newBuilder(URI.create(base() + "/v1/chat/completions"))
                .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    JsonNode admin(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base() + path))
                .header("X-Admin-Token", "prism-admin-demo").GET().build();
        return OM.readTree(http.send(req, HttpResponse.BodyHandlers.ofString()).body());
    }

    static String h(HttpResponse<?> r, String name) {
        return r.headers().firstValue(name).orElse(null);
    }

    static String errType(HttpResponse<String> r) throws IOException {
        return OM.readTree(r.body()).path("error").path("type").asText();
    }

    // ------------------------------------------------------------------ fake OpenAI-compatible provider
    static HttpServer fake(String name) {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("localhost", 0), 50);
            s.createContext("/v1/chat/completions", ex -> handle(name, ex));
            s.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            s.start();
            return s;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void handle(String name, HttpExchange ex) throws IOException {
        JsonNode body = OM.readTree(ex.getRequestBody());
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer mock-key-" + name).equals(auth)) {
            send(ex, 401, "{\"error\":{\"message\":\"bad key\"}}");
            return;
        }
        String mode = MODE.getOrDefault(name, "ok");
        if ("down".equals(mode)) {
            send(ex, 503, "{\"error\":{\"message\":\"down\"}}");
            return;
        }
        if ("429".equals(mode)) {
            send(ex, 429, "{\"error\":{\"message\":\"slow down\"}}");
            return;
        }
        if ("fail_once".equals(mode)) {
            MODE.put(name, "ok");
            send(ex, 500, "{\"error\":{\"message\":\"boom\"}}");
            return;
        }
        String model = body.path("model").asText();
        String text = "[" + name + ":" + model + "] answer from the fake provider";
        Map<String, Object> usage = Map.of("prompt_tokens", 10, "completion_tokens", 20, "total_tokens", 30);
        if (body.path("stream").asBoolean()) {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                for (String w : text.split(" ")) {
                    writeSse(out, Map.of("id", "c1", "object", "chat.completion.chunk", "created", 1, "model", model,
                            "choices", List.of(Map.of("index", 0, "delta", Map.of("content", w + " ")))));
                }
                writeSse(out, Map.of("id", "c1", "object", "chat.completion.chunk", "created", 1, "model", model,
                        "choices", List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", "stop")),
                        "usage", usage));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        send(ex, 200, OM.writeValueAsString(Map.of("id", "c1", "object", "chat.completion", "created", 1,
                "model", model, "usage", usage,
                "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                        "message", Map.of("role", "assistant", "content", text))))));
    }

    static void writeSse(OutputStream out, Object payload) throws IOException {
        out.write(("data: " + OM.writeValueAsString(payload) + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    static void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }
}
