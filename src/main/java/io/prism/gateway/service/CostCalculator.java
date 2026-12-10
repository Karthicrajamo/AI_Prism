package io.prism.gateway.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

import io.prism.gateway.config.GatewayConfig.Price;

/**
 * Cost from provider-reported usage and the price table, in exact decimal arithmetic.
 * The header and the usage store use the same 10-decimal scale, so summed headers
 * reconcile exactly with the usage API.
 */
public final class CostCalculator {

    public static final int SCALE = 10;
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    private final Map<String, Price> pricing;

    public CostCalculator(Map<String, Price> pricing) {
        this.pricing = pricing;
    }

    public BigDecimal cost(String model, long promptTokens, long completionTokens) {
        Price p = pricing.get(model);
        if (p == null) throw new IllegalArgumentException("no price for model " + model);
        BigDecimal raw = p.inputPer1m().multiply(BigDecimal.valueOf(promptTokens))
                .add(p.outputPer1m().multiply(BigDecimal.valueOf(completionTokens)));
        return raw.divide(MILLION, SCALE, RoundingMode.HALF_UP);
    }

    /** Header form: plain decimal, trailing zeros removed, "0" for zero. */
    public static String format(BigDecimal cost) {
        if (cost == null || cost.signum() == 0) return "0";
        return cost.setScale(SCALE, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
