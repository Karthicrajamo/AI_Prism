package io.prism.gateway.config;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The canonical seed data: price table, tenants, providers, aliases and retry policy.
 * Loaded once at startup from {@code prism.data-dir}. Validates that every alias model
 * is priced and served by a registered provider.
 */
public final class GatewayConfig {

    public record Price(BigDecimal inputPer1m, BigDecimal outputPer1m) {}

    /**
     * A registered upstream. The api key is a gateway secret and is masked in toString.
     * {@code models} maps a Prism model name (e.g. {@code gemma-4-31b}) to the id the upstream
     * expects (e.g. {@code google/gemma-4-31b-it:free}); unmapped names are sent as-is.
     * {@code readTimeout} overrides {@code prism.read-timeout} for slow upstreams (real LLMs); null = default.
     */
    public record ProviderSpec(String name, String baseUrl, String apiKey, Map<String, String> models,
                               java.time.Duration readTimeout) {
        public ProviderSpec(String name, String baseUrl, String apiKey) {
            this(name, baseUrl, apiKey, Map.of(), null);
        }

        public String upstreamModel(String model) {
            return models.getOrDefault(model, model);
        }

        @Override
        public String toString() {
            return "ProviderSpec[name=" + name + ", baseUrl=" + baseUrl + ", apiKey=***]";
        }
    }

    public record Alias(String alias, String primary, List<String> fallbacks) {}

    public record RetryPolicy(int maxAttempts, long initialBackoffMs, double backoffMultiplier) {}

    public record Tenant(String virtualKey, String team, BigDecimal monthlyBudgetUsd, int rpm, Integer tpm,
                         List<String> modelAllowlist, boolean cacheEnabled, Double similarityThreshold) {}

    private final Map<String, Price> pricing = new LinkedHashMap<>();
    private final List<Tenant> tenants = new ArrayList<>();
    private final Map<String, ProviderSpec> providers = new LinkedHashMap<>();
    private final Map<String, Alias> aliases = new LinkedHashMap<>();
    private Map<String, String> autoTiers = Map.of("simple", "fast", "complex", "smart");
    private RetryPolicy retry = new RetryPolicy(3, 200, 2.0);
    private double degradedErrorRate = 0.5;
    private long degradedP95Ms = 5000;
    private int healthWindowSeconds = 60;

    public static GatewayConfig load(Path dataDir, Map<String, String> baseUrlOverrides, ObjectMapper om)
            throws IOException {
        GatewayConfig c = new GatewayConfig();

        JsonNode pricing = om.readTree(dataDir.resolve("model_pricing.json").toFile());
        for (Iterator<Map.Entry<String, JsonNode>> it = pricing.fields(); it.hasNext(); ) {
            var e = it.next();
            if (e.getKey().startsWith("_")) continue;
            c.pricing.put(e.getKey(), new Price(e.getValue().get("input_per_1m").decimalValue(),
                    e.getValue().get("output_per_1m").decimalValue()));
        }

        JsonNode seed = om.readTree(dataDir.resolve("seed_keys.json").toFile());
        for (JsonNode t : seed.get("tenants")) {
            JsonNode rl = t.get("rate_limit");
            JsonNode sc = t.path("semantic_cache");
            List<String> allow = new ArrayList<>();
            t.get("model_allowlist").forEach(n -> allow.add(n.asText()));
            c.tenants.add(new Tenant(
                    t.get("virtual_key").asText(), t.get("team").asText(),
                    t.get("monthly_budget_usd").decimalValue(),
                    rl.get("requests_per_minute").asInt(),
                    rl.has("tokens_per_minute") ? rl.get("tokens_per_minute").asInt() : null,
                    allow, sc.path("enabled").asBoolean(false),
                    sc.has("similarity_threshold") ? sc.get("similarity_threshold").asDouble() : null));
        }

        Path cfgPath = dataDir.resolve("gateway_config.json");
        if (!Files.exists(cfgPath)) cfgPath = dataDir.resolve("gateway_config.sample.json");
        JsonNode cfg = om.readTree(cfgPath.toFile());
        for (JsonNode p : cfg.get("providers")) {
            String name = p.get("name").asText();
            String env = "PRISM_" + name.toUpperCase() + "_";
            String url = baseUrlOverrides.getOrDefault(name,
                    envOr(env + "BASE_URL", p.get("base_url").asText()));
            String key = envOr(env + "API_KEY", p.path("api_key").asText(""));
            Map<String, String> models = new LinkedHashMap<>();
            p.path("models").fields().forEachRemaining(f -> models.put(f.getKey(), f.getValue().asText()));
            java.time.Duration readTimeout = p.has("read_timeout_ms")
                    ? java.time.Duration.ofMillis(p.get("read_timeout_ms").asLong()) : null;
            c.providers.put(name, new ProviderSpec(name, stripSlash(url), key, Map.copyOf(models), readTimeout));
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = cfg.get("model_aliases").fields(); it.hasNext(); ) {
            var e = it.next();
            JsonNode spec = e.getValue();
            if (spec.has("route_by_difficulty")) {
                Map<String, String> tiers = new LinkedHashMap<>();
                spec.get("route_by_difficulty").fields()
                        .forEachRemaining(f -> tiers.put(f.getKey(), f.getValue().asText()));
                c.autoTiers = tiers;
                continue;
            }
            List<String> fb = new ArrayList<>();
            spec.path("fallbacks").forEach(n -> fb.add(n.asText()));
            c.aliases.put(e.getKey(), new Alias(e.getKey(), spec.get("primary").asText(), fb));
        }
        JsonNode r = cfg.path("retry");
        c.retry = new RetryPolicy(r.path("max_attempts").asInt(3), r.path("initial_backoff_ms").asLong(200),
                r.path("backoff_multiplier").asDouble(2.0));
        JsonNode d = cfg.path("degradation");
        c.degradedErrorRate = d.path("error_rate_threshold").asDouble(0.5);
        c.degradedP95Ms = d.path("p95_latency_ms").asLong(5000);
        c.healthWindowSeconds = d.path("window_seconds").asInt(60);

        c.validate();
        return c;
    }

    private void validate() {
        for (Alias a : aliases.values()) {
            List<String> models = new ArrayList<>(a.fallbacks());
            models.add(0, a.primary());
            for (String m : models) {
                if (!pricing.containsKey(m))
                    throw new IllegalStateException("alias " + a.alias() + ": model " + m + " missing from price table");
                if (providerForModel(m) == null)
                    throw new IllegalStateException("alias " + a.alias() + ": no provider serves " + m);
            }
        }
    }

    /**
     * A provider serves a model if the model is listed in its {@code models} map (e.g. ollama serves
     * {@code llama-3.2-3b}); otherwise models named {@code <provider>-<size>} resolve by prefix.
     */
    public ProviderSpec providerForModel(String model) {
        for (ProviderSpec p : providers.values()) {
            if (p.models().containsKey(model)) return p;
        }
        for (ProviderSpec p : providers.values()) {
            if (model.startsWith(p.name() + "-")) return p;
        }
        return null;
    }

    private static String envOr(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    public Map<String, Price> pricing() { return pricing; }
    public List<Tenant> tenants() { return tenants; }
    public Map<String, ProviderSpec> providers() { return providers; }
    public Map<String, Alias> aliases() { return aliases; }
    public Map<String, String> autoTiers() { return autoTiers; }
    public RetryPolicy retry() { return retry; }
    public double degradedErrorRate() { return degradedErrorRate; }
    public long degradedP95Ms() { return degradedP95Ms; }
    public int healthWindowSeconds() { return healthWindowSeconds; }
}
