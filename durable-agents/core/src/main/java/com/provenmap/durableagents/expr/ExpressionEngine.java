package com.provenmap.durableagents.expr;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Evaluates the expressions in graph specs: decision conditions, input mappings and approval limits.
 * The default is {@link JsonataExpressionEngine}; the choice of language is still an open question
 * in the spec, so it sits behind this interface.
 */
public interface ExpressionEngine {

    /** Evaluates {@code expression} against {@code context}. Returns a missing node when the result is undefined. */
    JsonNode evaluate(String expression, JsonNode context);

    /** Throws {@link ExpressionException} if the expression does not parse. */
    void check(String expression);

    default boolean evaluateBoolean(String expression, JsonNode context) {
        JsonNode r = evaluate(expression, context);
        if (r == null || r.isMissingNode() || r.isNull()) return false;
        if (r.isBoolean()) return r.booleanValue();
        if (r.isNumber()) return r.doubleValue() != 0;
        if (r.isTextual()) return !r.textValue().isEmpty();
        if (r.isContainerNode()) return !r.isEmpty();
        return true;
    }
}
