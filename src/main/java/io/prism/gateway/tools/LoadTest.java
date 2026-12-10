package io.prism.gateway.tools;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Concurrency load test for a Prism gateway (Java port of the starter pack's load_test.py).
 * <pre>
 *   java -jar target/prism-gateway.jar load --url http://localhost:8080 --key prism-sk-free-7g8h9i \
 *       --model fast --requests 30 --concurrency 10 --rpm-limit 10
 * </pre>
 * Fires a burst of concurrent, cache-busting requests and reports over-admission (accepted must not
 * exceed --rpm-limit), client-side accounting totals to reconcile with GET /admin/usage, and latency.
 * Cost headers are summed as exact decimals. Exit code 1 on over-admission or if nothing succeeded.
 */
public final class LoadTest {

    private static final String USAGE =
            "load --url http://localhost:8080 --key <key> [--model fast] [--requests 30] [--concurrency 10] [--rpm-limit 10]";

    record Outcome(String status, long latencyMs, BigDecimal cost, long promptTokens, long completionTokens,
                   boolean headersOk) {}

    public static void main(String[] argv) throws Exception {
        Args a = new Args(argv);
        String base = a.require("url", USAGE).replaceAll("/$", "");
        String key = a.require("key", USAGE);
        String model = a.get("model", "fast");
        int total = a.getInt("requests", 30);
        int concurrency = a.getInt("concurrency", 10);
        Integer rpmLimit = a.getInteger("rpm-limit");

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        List<Outcome> results = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger pending = new AtomicInteger(total);

        System.out.printf("Bursting %d requests at concurrency %d ...%n", total, concurrency);
        long burstStart = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(concurrency, total)));
        for (int w = 0; w < Math.min(concurrency, total); w++) {
            pool.submit(() -> {
                while (pending.getAndDecrement() > 0) results.add(fire(http, base, key, model));
            });
        }
        pool.shutdown();
        pool.awaitTermination(10, TimeUnit.MINUTES);
        double burstSeconds = (System.nanoTime() - burstStart) / 1e9;

        List<Outcome> accepted = results.stream().filter(r -> r.status.equals("200")).toList();
        List<Outcome> limited = results.stream().filter(r -> r.status.equals("429")).toList();
        List<Outcome> other = results.stream().filter(r -> !r.status.equals("200") && !r.status.equals("429")).toList();
        List<Long> lat = new ArrayList<>(accepted.stream().map(Outcome::latencyMs).sorted().toList());
        if (lat.isEmpty()) lat.add(0L);

        System.out.printf("%nBurst finished in %.1fs%n", burstSeconds);
        System.out.printf("  accepted (200):      %d%n", accepted.size());
        System.out.printf("  rate limited (429):  %d%n", limited.size());
        if (!other.isEmpty()) {
            TreeSet<String> kinds = new TreeSet<>();
            other.forEach(o -> kinds.add(o.status));
            System.out.printf("  other outcomes:      %d  %s%n", other.size(), kinds);
        }
        long avg = Math.round(lat.stream().mapToLong(Long::longValue).average().orElse(0));
        long p95 = lat.get(Math.max(0, (int) (lat.size() * 0.95) - 1));
        System.out.printf("  latency avg/p95 ms:  %d / %d%n", avg, p95);

        long missing = accepted.stream().filter(o -> !o.headersOk).count();
        if (missing > 0) System.out.printf("  WARNING: %d accepted responses missing x-prism-* headers%n", missing);

        List<BigDecimal> costs = accepted.stream().map(Outcome::cost).filter(c -> c != null).toList();
        BigDecimal costSum = costs.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        System.out.println("\nClient-side accounting totals - compare with GET /admin/usage for this key:");
        System.out.printf("  accepted requests:   %d%n", accepted.size());
        System.out.printf("  prompt tokens:       %d%n", accepted.stream().mapToLong(Outcome::promptTokens).sum());
        System.out.printf("  completion tokens:   %d%n", accepted.stream().mapToLong(Outcome::completionTokens).sum());
        if (!costs.isEmpty()) {
            System.out.printf("  sum of cost headers: %s USD (%d of %d had a numeric header)%n",
                    costSum.stripTrailingZeros().toPlainString(), costs.size(), accepted.size());
        }

        boolean failed = false;
        if (accepted.isEmpty()) {
            System.out.println("\nFAIL: no request succeeded - is the gateway up and the key valid?");
            failed = true;
        }
        if (rpmLimit != null) {
            int over = accepted.size() - rpmLimit;
            if (burstSeconds > 60) {
                System.out.printf("%nNOTE: burst took %.0fs (>1 minute); the over-admission check is only "
                        + "meaningful for bursts inside one rate-limit window.%n", burstSeconds);
            } else if (over > 0) {
                System.out.printf("%nFAIL: over-admission - %d accepted but the limit is %d. The rate limiter has a race.%n",
                        accepted.size(), rpmLimit);
                failed = true;
            } else {
                System.out.printf("%nOver-admission check OK: %d accepted <= limit %d.%n", accepted.size(), rpmLimit);
            }
        }
        System.exit(failed ? 1 : 0);
    }

    private static Outcome fire(HttpClient http, String base, String key, String model) {
        String salt = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String body = Json.write(Map.of("model", model, "messages",
                List.of(Map.of("role", "user", "content", "(" + salt + ") What is a message queue and when should I use one?"))));
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        long t0 = System.nanoTime();
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (res.statusCode() != 200) return new Outcome(String.valueOf(res.statusCode()), ms, null, 0, 0, false);
            Object json = Json.parse(res.body());
            var h = res.headers();
            boolean headersOk = h.firstValue("x-prism-provider").isPresent() && h.firstValue("x-prism-cache").isPresent()
                    && h.firstValue("x-prism-cost-usd").isPresent();
            BigDecimal cost = null;
            try {
                cost = h.firstValue("x-prism-cost-usd").map(BigDecimal::new).orElse(null);
            } catch (NumberFormatException ignored) {
                // non-numeric header counts as missing
            }
            return new Outcome("200", ms, cost, Json.longAt(json, 0, "usage", "prompt_tokens"),
                    Json.longAt(json, 0, "usage", "completion_tokens"), headersOk);
        } catch (Exception e) {
            return new Outcome("error: " + e.getClass().getSimpleName(), (System.nanoTime() - t0) / 1_000_000, null, 0, 0, false);
        }
    }
}
