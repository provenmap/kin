package com.provenmap.durableagents.model;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.HashMap;
import java.util.Map;

/** Prices per million input and output tokens, by model name. Unknown models cost zero. */
public final class PriceTable {

    public record Price(BigDecimal inputPerMillion, BigDecimal outputPerMillion) {}

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);
    private final Map<String, Price> prices = new HashMap<>();

    public static PriceTable free() {
        return new PriceTable();
    }

    public PriceTable price(String model, String inputPerMillion, String outputPerMillion) {
        prices.put(model, new Price(new BigDecimal(inputPerMillion), new BigDecimal(outputPerMillion)));
        return this;
    }

    /** The price of one output token, or zero when the model has no price. Budgets use it to size a reply. */
    public BigDecimal outputPerToken(String model) {
        Price p = prices.get(model);
        return p == null ? BigDecimal.ZERO : p.outputPerMillion.divide(MILLION, MathContext.DECIMAL64);
    }

    public BigDecimal cost(String model, TokenUsage usage) {
        Price p = prices.get(model);
        if (p == null) return BigDecimal.ZERO;
        return p.inputPerMillion.multiply(BigDecimal.valueOf(usage.inputTokens()))
                .add(p.outputPerMillion.multiply(BigDecimal.valueOf(usage.outputTokens())))
                .divide(MILLION, MathContext.DECIMAL64);
    }
}
