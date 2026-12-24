package com.provenmap.durableagents.expr;

import com.dashjoin.jsonata.Jsonata;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.provenmap.durableagents.json.Json;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** JSONata expressions (https://jsonata.org), through the dashjoin Java implementation. */
public final class JsonataExpressionEngine implements ExpressionEngine {

    private final Map<String, Boolean> checked = new ConcurrentHashMap<>();

    @Override
    public JsonNode evaluate(String expression, JsonNode context) {
        try {
            Jsonata compiled = Jsonata.jsonata(expression);
            Object input = context == null ? null : Json.mapper().treeToValue(context, Object.class);
            Object result = compiled.evaluate(input);
            if (result == null) return MissingNode.getInstance();
            if (result == Jsonata.NULL_VALUE) return com.fasterxml.jackson.databind.node.NullNode.getInstance();
            return Json.mapper().valueToTree(result);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ExpressionException("Expression \"" + expression + "\" failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void check(String expression) {
        if (checked.containsKey(expression)) return;
        try {
            Jsonata.jsonata(expression);
            checked.put(expression, Boolean.TRUE);
        } catch (RuntimeException e) {
            throw new ExpressionException("Expression \"" + expression + "\" does not parse: " + e.getMessage(), e);
        }
    }
}
