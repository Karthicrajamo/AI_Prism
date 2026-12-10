package io.prism.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.prism.gateway.service.CachePolicy;
import io.prism.gateway.provider.ConceptEmbeddingModel;
import io.prism.gateway.provider.ConceptEncoder;
import io.prism.gateway.config.GatewayConfig.Price;
import io.prism.gateway.service.CostCalculator;
import io.prism.gateway.service.SlidingWindowRateLimiter;
import io.prism.gateway.service.DifficultyRouter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class UnitTests {

    private static final Map<String, Price> PRICING = Map.of(
            "alpha-small", new Price(new BigDecimal("0.15"), new BigDecimal("0.60")),
            "alpha-large", new Price(new BigDecimal("3.00"), new BigDecimal("15.00")));

    // ------------------------------------------------------------------ cost
    @Test
    void costUsesPriceTableExactly() {
        CostCalculator c = new CostCalculator(PRICING);
        // 10 in, 20 out on alpha-small = (10*0.15 + 20*0.60) / 1e6
        assertThat(c.cost("alpha-small", 10, 20)).isEqualByComparingTo("0.0000135");
        assertThat(c.cost("alpha-large", 1_000_000, 0)).isEqualByComparingTo("3");
        assertThat(c.cost("alpha-small", 0, 0)).isEqualByComparingTo("0");
        assertThatThrownBy(() -> c.cost("nope", 1, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void costHeaderFormatRoundTrips() {
        BigDecimal cost = new CostCalculator(PRICING).cost("alpha-small", 12, 25);
        assertThat(new BigDecimal(CostCalculator.format(cost))).isEqualByComparingTo(cost);
        assertThat(CostCalculator.format(BigDecimal.ZERO)).isEqualTo("0");
        assertThat(CostCalculator.format(new BigDecimal("0.0000147000"))).isEqualTo("0.0000147");
    }

    // ------------------------------------------------------------------ limiter
    @Test
    void limiterAdmitsUpToLimitThenRejects() {
        SlidingWindowRateLimiter lim = new SlidingWindowRateLimiter();
        for (int i = 0; i < 3; i++) assertThat(lim.tryAcquire("k", 3).admitted()).isTrue();
        SlidingWindowRateLimiter.Decision d = lim.tryAcquire("k", 3);
        assertThat(d.admitted()).isFalse();
        assertThat(d.retryAfterSeconds()).isPositive();
    }

    @Test
    void limiterWindowSlides() {
        AtomicLong now = new AtomicLong(0);
        SlidingWindowRateLimiter lim = new SlidingWindowRateLimiter(60_000_000_000L, now::get);
        lim.tryAcquire("k", 2);
        lim.tryAcquire("k", 2);
        assertThat(lim.tryAcquire("k", 2).admitted()).isFalse();
        now.set(60_000_000_001L);
        assertThat(lim.tryAcquire("k", 2).admitted()).isTrue();
    }

    @Test
    void limiterIsRaceSafeUnderConcurrency() throws InterruptedException {
        SlidingWindowRateLimiter lim = new SlidingWindowRateLimiter();
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException ignored) {
                    return;
                }
                if (lim.tryAcquire("tenant", 10).admitted()) admitted.incrementAndGet();
            }));
        }
        go.countDown();
        for (Thread t : threads) t.join();
        assertThat(admitted.get()).isEqualTo(10);
    }

    // ------------------------------------------------------------------ router
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Prove that the square root of 2 is irrational.|smart",
            "What is the capital of France?|fast",
            "Design a schema for multi-tenant billing and explain your trade-offs.|smart",
            "Translate 'good morning' to Spanish.|fast"})
    void routerTiers(String prompt, String tier) {
        assertThat(new DifficultyRouter().classify(prompt).tier()).isEqualTo(tier);
    }

    @Test
    void routerJudgesTheTaskNotTheDataPayload() {
        StringBuilder roster = new StringBuilder();
        for (int i = 0; i < 60; i++) roster.append("Day ").append(i).append(" - Person ").append(i).append(", ");
        String prompt = "Here is the roster: " + roster + "end. Who is on call on Day 4?";
        assertThat(DifficultyRouter.lengthBaseline(prompt)).isEqualTo("smart");   // the trap
        DifficultyRouter.RouteDecision d = new DifficultyRouter().classify(prompt);
        assertThat(d.tier()).isEqualTo("fast");
        assertThat(d.reason()).contains("task text");
    }

    // ------------------------------------------------------------------ cache
    private static double sim(String a, String b) {
        ConceptEmbeddingModel m = new ConceptEmbeddingModel();   // through the Spring AI EmbeddingModel API
        return ConceptEncoder.cosine(m.embed(a), m.embed(b));
    }

    @Test
    void paraphrasesMatch() {
        assertThat(sim("How do I reset my password on the dashboard?",
                "What are the steps to reset my dashboard password?")).isGreaterThanOrEqualTo(0.92);
        assertThat(sim("What is the refund policy for annual plans?",
                "If I bought an annual plan, can I get my money back?")).isGreaterThanOrEqualTo(0.92);
    }

    @Test
    void nearMissAndUnrelatedDoNotMatch() {
        assertThat(sim("How do I reset my password on the dashboard?",
                "How do I reset my two-factor authentication on the dashboard?")).isLessThan(0.85);
        assertThat(sim("What is a load balancer?", "Compare TCP and UDP for game servers.")).isLessThan(0.3);
        assertThat(sim("(aaaa1111) How do I reset my password on the dashboard?",
                "(bbbb2222) How do I reset my password on the dashboard?")).isLessThan(0.85);
    }

    @Test
    void cacheEligibilityRules() {
        assertThat(CachePolicy.check(List.of(Map.of("role", "user", "content", "What is DNS?"))).eligible()).isTrue();
        assertThat(CachePolicy.check(List.of(Map.of("role", "user", "content", "a"),
                Map.of("role", "assistant", "content", "b"), Map.of("role", "user", "content", "c"))).reason())
                .isEqualTo("multi-turn conversation");
        assertThat(CachePolicy.check(List.of(Map.of("role", "user",
                "content", "What is the current status of payments?"))).eligible()).isFalse();
        assertThat(CachePolicy.systemScope(List.of(Map.of("role", "system", "content", "be brief")))).startsWith("|sys:");
    }
}
