package io.prism.gateway.service;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Race-safe sliding-window limiter for a single gateway instance.
 *
 * <p>Prune, compare and record happen inside one lock per key, so two concurrent
 * requests can never both observe "9 of 10 used" and both be admitted (the
 * read-then-write race the load test checks for).
 */
public final class SlidingWindowRateLimiter {

    public record Decision(boolean admitted, long retryAfterSeconds) {}

    private final ConcurrentHashMap<String, ArrayDeque<Long>> windows = new ConcurrentHashMap<>();
    private final long windowNanos;
    private final LongSupplier clock;

    public SlidingWindowRateLimiter() {
        this(60_000_000_000L, System::nanoTime);
    }

    public SlidingWindowRateLimiter(long windowNanos, LongSupplier clock) {
        this.windowNanos = windowNanos;
        this.clock = clock;
    }

    public Decision tryAcquire(String key, int limit) {
        ArrayDeque<Long> q = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            long now = clock.getAsLong();
            while (!q.isEmpty() && q.peekFirst() <= now - windowNanos) q.pollFirst();
            if (q.size() >= limit) {
                long waitNanos = q.peekFirst() + windowNanos - now;
                return new Decision(false, Math.max(1, (long) Math.ceil(waitNanos / 1e9)));
            }
            q.addLast(now);
            return new Decision(true, 0);
        }
    }
}
