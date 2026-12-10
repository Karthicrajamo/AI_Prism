package io.prism.gateway.provider;

import java.util.List;
import java.util.Map;

/**
 * The only seam between the gateway core and an upstream provider. The core never sees
 * provider credentials, URLs or client libraries; tests and demos swap implementations
 * (Spring AI against the mocks, a real provider, or an in-process fake) without touching it.
 */
public interface ProviderAdapter {

    String name();

    /** Non-streaming completion. Throws {@link UpstreamException} on any upstream failure. */
    Completion complete(String model, List<Map<String, Object>> messages, Double temperature);

    /**
     * Opens a stream and blocks only until the FIRST chunk arrives (or the upstream fails),
     * so the caller can still fail over before any byte is sent to the client.
     */
    ChunkStream openStream(String model, List<Map<String, Object>> messages, Double temperature);

    record Completion(String id, long created, String model, String content, String finishReason,
                      int promptTokens, int completionTokens) {}

    record Chunk(String id, Long created, String model, String role, String content, String finishReason,
                 Integer promptTokens, Integer completionTokens) {
        public boolean hasUsage() {
            return promptTokens != null || completionTokens != null;
        }
    }

    /** A stream whose first chunk has already been received. Always close it. */
    interface ChunkStream extends AutoCloseable {
        boolean hasNext();   // may throw UpstreamException mid-stream

        Chunk next();

        @Override
        void close();
    }
}
