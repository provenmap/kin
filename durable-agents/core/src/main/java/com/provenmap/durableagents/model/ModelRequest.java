package com.provenmap.durableagents.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * One call to a model.
 *
 * @param model           the model name, as the gateway knows it (for example {@code ollama:llama3.2})
 * @param outputSchema    JSON Schema the final answer must match, or null for free text
 * @param maxOutputTokens upper bound on generated tokens; 0 means the gateway default
 */
public record ModelRequest(String model, List<ChatMessage> messages, List<ToolSpec> tools, JsonNode outputSchema,
                           int maxOutputTokens) {
    public ModelRequest {
        messages = List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public ModelRequest withModel(String newModel) {
        return new ModelRequest(newModel, messages, tools, outputSchema, maxOutputTokens);
    }

    public ModelRequest withMessages(List<ChatMessage> newMessages) {
        return new ModelRequest(model, newMessages, tools, outputSchema, maxOutputTokens);
    }
}
