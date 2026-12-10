package io.prism.gateway.config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.prism.gateway.provider.ConceptEmbeddingModel;
import io.prism.gateway.service.SemanticCache;
import io.prism.gateway.service.CostCalculator;
import io.prism.gateway.provider.ProviderAdapter;
import io.prism.gateway.provider.ProviderHealth;
import io.prism.gateway.provider.ProviderRegistry;
import io.prism.gateway.provider.SpringAiOpenAiAdapter;
import io.prism.gateway.service.SlidingWindowRateLimiter;
import io.prism.gateway.service.DifficultyRouter;
import io.prism.gateway.repository.GatewayRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the gateway: seed data, one Spring AI adapter per provider, embedding model, cache, limiter. */
@Configuration
public class GatewayBeans {

    private static final Logger log = LoggerFactory.getLogger(GatewayBeans.class);

    @Bean
    GatewayConfig gatewayConfig(PrismProperties props, ObjectMapper om) throws IOException {
        GatewayConfig cfg = GatewayConfig.load(Path.of(props.dataDir()), props.providerBaseUrls(), om);
        log.info("Loaded {} providers {}, aliases {}, {} tenants", cfg.providers().size(),
                cfg.providers().keySet(), cfg.aliases().keySet(), cfg.tenants().size());
        return cfg;
    }

    @Bean
    ProviderHealth providerHealth(GatewayConfig cfg) {
        return new ProviderHealth(cfg.healthWindowSeconds());
    }

    @Bean
    ProviderRegistry providerRegistry(GatewayConfig cfg, PrismProperties props, ProviderHealth health) {
        Map<String, ProviderAdapter> adapters = new LinkedHashMap<>();
        cfg.providers().values().forEach(spec -> adapters.put(spec.name(), new SpringAiOpenAiAdapter(spec, props, health)));
        return new ProviderRegistry(adapters);
    }

    /**
     * The cache's Spring AI EmbeddingModel. Default: the offline concept embedder (thresholds in
     * seed_keys.json are tuned for it). With prism.embedder=openai and OPENAI_API_KEY set, Spring AI's
     * OpenAiEmbeddingModel is used instead; re-tune the thresholds if you switch.
     */
    @Bean
    EmbeddingModel cacheEmbeddingModel(PrismProperties props) {
        if ("openai".equalsIgnoreCase(props.embedder())) {
            String key = System.getenv("OPENAI_API_KEY");
            if (key == null || key.isBlank()) throw new IllegalStateException("prism.embedder=openai needs OPENAI_API_KEY");
            OpenAiApi api = OpenAiApi.builder().apiKey(key).build();
            return new OpenAiEmbeddingModel(api, MetadataMode.EMBED,
                    OpenAiEmbeddingOptions.builder().model("text-embedding-3-small").build());
        }
        return new ConceptEmbeddingModel();
    }

    @Bean
    SemanticCache semanticCache(GatewayRepository store, EmbeddingModel cacheEmbeddingModel, PrismProperties props) {
        String name = "openai".equalsIgnoreCase(props.embedder()) ? "openai:text-embedding-3-small" : ConceptEmbeddingModel.NAME;
        return new SemanticCache(store, cacheEmbeddingModel, name, props.cacheTtl(), props.cacheMaxEntriesPerKey());
    }

    @Bean
    SlidingWindowRateLimiter rateLimiter() {
        return new SlidingWindowRateLimiter();
    }

    @Bean
    DifficultyRouter difficultyRouter(GatewayConfig cfg) {
        return new DifficultyRouter(cfg.autoTiers());
    }

    @Bean
    CostCalculator costCalculator(GatewayConfig cfg) {
        return new CostCalculator(cfg.pricing());
    }

    /**
     * Seed tenants once the schema exists (JdbcTemplate users are created after schema.sql runs) and
     * before the server accepts traffic. Insert-if-missing, so restarts keep history.
     */
    @Bean
    InitializingBean tenantSeeder(GatewayRepository store, GatewayConfig cfg) {
        return () -> store.seed(cfg.tenants());
    }
}
