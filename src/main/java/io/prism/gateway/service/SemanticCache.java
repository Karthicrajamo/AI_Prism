package io.prism.gateway.service;

import io.prism.gateway.provider.ConceptEncoder;
import java.time.Duration;

import io.prism.gateway.repository.GatewayRepository;
import io.prism.gateway.repository.GatewayRepository.CacheCandidate;
import org.springframework.ai.embedding.EmbeddingModel;

/**
 * Per-tenant semantic response cache.
 *
 * <p>Entries are keyed by (virtual key, scope), where scope is the requested model plus a hash of
 * any system prompt. A lookup only ever reads the caller's own rows, so there is no code path
 * for a cross-tenant hit. Similarity is cosine over vectors from a Spring AI {@link EmbeddingModel}.
 */
public class SemanticCache {

    public record Hit(String responseJson, double similarity) {}

    private final GatewayRepository store;
    private final EmbeddingModel embeddingModel;
    private final String embedderName;
    private final long ttlMillis;
    private final int maxEntriesPerKey;

    public SemanticCache(GatewayRepository store, EmbeddingModel embeddingModel, String embedderName,
                         Duration ttl, int maxEntriesPerKey) {
        this.store = store;
        this.embeddingModel = embeddingModel;
        this.embedderName = embedderName;
        this.ttlMillis = ttl.toMillis();
        this.maxEntriesPerKey = maxEntriesPerKey;
    }

    /** Best match at or above the threshold, or null. */
    public Hit lookup(String virtualKey, String scope, String text, double threshold) {
        float[] q = embeddingModel.embed(text);
        CacheCandidate best = null;
        double bestSim = 0;
        for (CacheCandidate c : store.cacheCandidates(virtualKey, scope)) {
            double sim = ConceptEncoder.cosine(q, c.embedding());
            if (sim > bestSim) {
                best = c;
                bestSim = sim;
            }
        }
        if (best != null && bestSim >= threshold) {
            store.cacheHit(best.id());
            return new Hit(best.responseJson(), bestSim);
        }
        return null;
    }

    public void put(String virtualKey, String scope, String text, String responseJson) {
        store.cachePut(virtualKey, scope, text, embeddingModel.embed(text), responseJson, ttlMillis, maxEntriesPerKey);
    }

    public String embedderName() {
        return embedderName;
    }
}
