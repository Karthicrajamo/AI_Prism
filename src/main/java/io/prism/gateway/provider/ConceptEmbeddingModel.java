package io.prism.gateway.provider;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/**
 * Spring AI {@link EmbeddingModel} backed by the offline {@link ConceptEncoder}.
 *
 * <p>Because the semantic cache depends only on Spring AI's {@code EmbeddingModel} interface,
 * a neural model (for example {@code OpenAiEmbeddingModel} or an Ollama embedding model) is
 * a configuration swap: set {@code prism.embedder=openai}. Thresholds would need re-tuning,
 * because neural cosine scores are distributed differently.
 */
public class ConceptEmbeddingModel implements EmbeddingModel {

    public static final String NAME = "concept-hash-v1";

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<Embedding> out = new ArrayList<>();
        int i = 0;
        for (String text : request.getInstructions()) {
            out.add(new Embedding(ConceptEncoder.encode(text), i++));
        }
        return new EmbeddingResponse(out);
    }

    @Override
    public float[] embed(Document document) {
        return ConceptEncoder.encode(document.getText());
    }

    // overrides EmbeddingModel's default method (no @Override, to stay source-compatible across Spring AI versions)
    public float[] embed(String text) {
        return ConceptEncoder.encode(text);
    }

    public int dimensions() {
        return ConceptEncoder.DIMENSIONS;
    }
}
