package io.prism.gateway.config;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Runtime settings bound from the {@code prism.*} block of application.yml. */
@ConfigurationProperties(prefix = "prism")
public record PrismProperties(
        @DefaultValue("data") String dataDir,
        @DefaultValue("prism-admin-demo") String adminToken,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("2500ms") Duration readTimeout,
        @DefaultValue("16") int maxUpstreamConnections,
        @DefaultValue("10s") Duration poolTimeout,
        @DefaultValue("1h") Duration cacheTtl,
        @DefaultValue("500") int cacheMaxEntriesPerKey,
        @DefaultValue("concept") String embedder,
        /* Start the two mock AI providers (alpha :9001, beta :9002) inside the app, so one command runs everything. */
        @DefaultValue("false") boolean startMocks,
        /* Optional per-provider base URL overrides, e.g. prism.provider-base-urls.alpha=http://... */
        Map<String, String> providerBaseUrls) {

    public Map<String, String> providerBaseUrls() {
        return providerBaseUrls == null ? Map.of() : providerBaseUrls;
    }
}
