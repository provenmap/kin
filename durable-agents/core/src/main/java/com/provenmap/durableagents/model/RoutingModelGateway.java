package com.provenmap.durableagents.model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Sends each request to a gateway chosen by the model name's prefix, so that
 * {@code ollama:llama3.2} and {@code openai:gpt-4o-mini} can be served by different gateways.
 * The longest matching prefix wins; a gateway registered for "" catches everything else.
 */
public final class RoutingModelGateway implements ModelGateway {

    private final Map<String, ModelGateway> routes = new LinkedHashMap<>();

    public RoutingModelGateway route(String modelPrefix, ModelGateway gateway) {
        routes.put(modelPrefix, gateway);
        return this;
    }

    @Override
    public CompletionStage<ModelResponse> call(ModelRequest request, TokenListener listener) {
        String best = null;
        for (String prefix : routes.keySet()) {
            if (request.model() != null && request.model().startsWith(prefix)
                    && (best == null || prefix.length() > best.length())) {
                best = prefix;
            }
        }
        if (best == null) {
            return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.UNKNOWN_MODEL,
                    "No model gateway is registered for model " + request.model()));
        }
        return routes.get(best).call(request, listener);
    }
}
