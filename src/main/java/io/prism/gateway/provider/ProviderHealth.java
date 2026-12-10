package io.prism.gateway.provider;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Rolling window of upstream outcomes per provider, for GET /admin/providers/health. */
public final class ProviderHealth {

    private record Event(long atNanos, boolean ok, double latencyMs) {}

    private final Map<String, ArrayDeque<Event>> events = new ConcurrentHashMap<>();
    private final long windowNanos;
    private final int windowSeconds;

    public ProviderHealth(int windowSeconds) {
        this.windowSeconds = windowSeconds;
        this.windowNanos = windowSeconds * 1_000_000_000L;
    }

    public void record(String provider, boolean ok, long startNanos) {
        long now = System.nanoTime();
        ArrayDeque<Event> q = events.computeIfAbsent(provider, k -> new ArrayDeque<>());
        synchronized (q) {
            q.addLast(new Event(now, ok, (now - startNanos) / 1e6));
            while (!q.isEmpty() && q.peekFirst().atNanos() < now - windowNanos) q.pollFirst();
        }
    }

    public List<Map<String, Object>> snapshot(Collection<String> providers, double errorThreshold, long p95LimitMs) {
        long now = System.nanoTime();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String name : providers) {
            List<Event> evs = new ArrayList<>();
            ArrayDeque<Event> q = events.get(name);
            if (q != null) {
                synchronized (q) {
                    for (Event e : q) if (e.atNanos() >= now - windowNanos) evs.add(e);
                }
            }
            int total = evs.size();
            long errors = evs.stream().filter(e -> !e.ok()).count();
            List<Double> lats = evs.stream().map(Event::latencyMs).sorted().toList();
            double p95 = lats.isEmpty() ? 0 : lats.get(Math.max(0, (int) (lats.size() * 0.95) - 1));
            double rate = total == 0 ? 0 : (double) errors / total;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("provider", name);
            m.put("requests", total);
            m.put("errors", errors);
            m.put("error_rate", Math.round(rate * 1000) / 1000.0);
            m.put("p95_latency_ms", Math.round(p95));
            m.put("healthy", rate < errorThreshold && p95 < p95LimitMs);
            m.put("window_seconds", windowSeconds);
            out.add(m);
        }
        return out;
    }
}
