package io.prism.gateway.provider;

import java.util.Map;

/** Adapters by provider name ("alpha", "beta", ...). */
public record ProviderRegistry(Map<String, ProviderAdapter> adapters) {

    public ProviderAdapter get(String providerName) {
        return adapters.get(providerName);
    }
}
