package io.prism.gateway.tools;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Smoke test for a Prism gateway (Java port of the starter pack's smoke_test.py, same checks).
 * <pre>
 *   java -jar target/prism-gateway.jar smoke --url http://localhost:8080 --key &lt;virtual-key&gt; [--model fast]
 * </pre>
 * Checks: (1) non-streaming completion and header contract, (2) streaming SSE ending in [DONE],
 * (3) invalid key rejected, (4) unknown model rejected with an explanation, (5) identical repeat is
 * a cache hit, (6) paraphrases hit the cache (each pair soft; at least one must hit), (7) an
 * unrelated prompt misses. Exit code 1 if any hard check fails.
 */
public final class SmokeTest {

    private static final String USAGE = "smoke --url http://localhost:8080 --key <virtual-key> [--model fast]";

    record Result(String tag, String name, String detail) {}

    record Reply(int status, Map<String, String> headers, String raw, Object json) {
        String header(String h) {
            return headers.getOrDefault(h, "missing");
        }
    }

    private final List<Result> results = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String base;

    SmokeTest(String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public static void main(String[] argv) throws Exception {
        Args a = new Args(argv);
        SmokeTest t = new SmokeTest(a.require("url", USAGE));
        int failures = t.run(a.require("key", USAGE), a.get("model", "fast"));
        System.exit(failures > 0 ? 1 : 0);
    }

    int run(String key, String model) throws Exception {
        String salt = UUID.randomUUID().toString().replace("-", "").substring(0, 8);   // keeps this run out of earlier caches

        System.out.println("\n[1] Non-streaming completion + header contract");
        Reply r = post(key, body(model, "(" + salt + ") What is a load balancer?", false));
        record("returns 200", r.status == 200, "got " + r.status, false);
        record("body has choices and usage",
                Json.at(r.json, "choices") instanceof List<?> l && !l.isEmpty() && Json.at(r.json, "usage") != null, "", false);
        for (String h : List.of("x-prism-provider", "x-prism-cache", "x-prism-cost-usd")) {
            record("header " + h + " present", r.headers.containsKey(h), r.header(h), false);
        }
        record("first request is a cache miss", "miss".equals(r.headers.get("x-prism-cache")), r.header("x-prism-cache"), false);

        System.out.println("\n[2] Streaming");
        r = post(key, body(model, "(" + salt + ") Explain SSE briefly.", true));
        record("returns 200", r.status == 200, "got " + r.status, false);
        String ct = r.headers.getOrDefault("content-type", "");
        record("content-type is text/event-stream", ct.contains("text/event-stream"), ct, false);
        List<String> lines = r.raw.lines().filter(l -> l.startsWith("data: ")).toList();
        record("received multiple SSE chunks", lines.size() >= 3, lines.size() + " data lines", false);
        record("stream ends with [DONE]", !lines.isEmpty() && lines.get(lines.size() - 1).equals("data: [DONE]"), "", false);

        System.out.println("\n[3] Auth");
        r = post("definitely-not-a-real-key", body(model, "hello", false));
        record("invalid key rejected with 401/403", r.status == 401 || r.status == 403, "got " + r.status, false);

        System.out.println("\n[4] Unknown model");
        r = post(key, body("no-such-model-xyz", "hello", false));
        record("unknown model rejected with 4xx", r.status >= 400 && r.status < 500, "got " + r.status, false);
        record("error body explains the problem", Json.at(r.json, "error") != null,
                r.raw.substring(0, Math.min(80, r.raw.length())), false);

        System.out.println("\n[5] Semantic cache: exact repeat");
        String prompt = "(" + salt + ") How do I reset my password on the dashboard?";
        post(key, body(model, prompt, false));
        r = post(key, body(model, prompt, false));
        record("identical repeat is a cache hit", "hit".equals(r.headers.get("x-prism-cache")), r.header("x-prism-cache"), false);

        System.out.println("\n[6] Semantic cache: paraphrases (each pair soft; at least one pair must hit)");
        r = post(key, body(model, "(" + salt + ") What are the steps to reset my dashboard password?", false));
        boolean hitA = "hit".equals(r.headers.get("x-prism-cache"));
        record("pair A paraphrase is a cache hit", hitA, r.header("x-prism-cache"), true);
        post(key, body(model, "(" + salt + ") What is the refund policy for annual plans?", false));
        r = post(key, body(model, "(" + salt + ") If I bought an annual plan, can I get my money back?", false));
        boolean hitB = "hit".equals(r.headers.get("x-prism-cache"));
        record("pair B paraphrase is a cache hit", hitB, r.header("x-prism-cache"), true);
        record("matching is semantic, not exact-only (at least one pair hit)", hitA || hitB, "", false);

        System.out.println("\n[7] Semantic cache: unrelated prompt");
        r = post(key, body(model, "(" + salt + ") Compare TCP and UDP for game servers.", false));
        record("unrelated prompt is a cache miss", "miss".equals(r.headers.get("x-prism-cache")), r.header("x-prism-cache"), false);

        long fails = results.stream().filter(x -> x.tag.equals("FAIL")).count();
        long warns = results.stream().filter(x -> x.tag.equals("WARN")).count();
        System.out.println("\n" + "=".repeat(50));
        System.out.printf("  %d passed, %d warnings, %d failed%n", results.size() - fails - warns, warns, fails);
        return (int) fails;
    }

    private void record(String name, boolean ok, String detail, boolean soft) {
        String tag = ok ? "PASS" : soft ? "WARN" : "FAIL";
        results.add(new Result(tag, name, detail));
        System.out.printf("  %-4s  %s%s%n", tag, name, detail == null || detail.isEmpty() ? "" : "  (" + detail + ")");
    }

    static Map<String, Object> body(String model, String prompt, boolean stream) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("model", model);
        b.put("messages", List.of(Map.of("role", "user", "content", prompt)));
        if (stream) b.put("stream", true);
        return b;
    }

    private Reply post(String key, Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        Map<String, String> headers = new LinkedHashMap<>();
        res.headers().map().forEach((k, v) -> headers.put(k.toLowerCase(), v.isEmpty() ? "" : v.get(0)));
        Object json = null;
        try {
            json = Json.parse(res.body());
        } catch (RuntimeException notJson) {
            // streaming bodies and plain-text errors are kept raw
        }
        return new Reply(res.statusCode(), headers, res.body(), json);
    }
}
