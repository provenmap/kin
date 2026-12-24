package com.provenmap.durableagents.model;

import java.util.concurrent.CompletionStage;

/**
 * The only way the library reaches a model. Implementations must not block the calling thread.
 * The default implementation is LangChain4j (module {@code durable-agents-langchain4j});
 * {@link ScriptedModelGateway} serves tests and demos that need no model at all.
 */
public interface ModelGateway {

    /**
     * Calls the model. Tokens are passed to {@code listener} as they arrive, when the gateway streams;
     * the returned stage completes with the full response.
     */
    CompletionStage<ModelResponse> call(ModelRequest request, TokenListener listener);

    default CompletionStage<ModelResponse> call(ModelRequest request) {
        return call(request, TokenListener.NONE);
    }
}
