package com.provenmap.durableagents.model;

import java.util.List;

/** What the model returned: text, tool calls, or both. */
public record ModelResponse(String text, List<ToolCallRequest> toolCalls, TokenUsage usage, String model) {
    public ModelResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        usage = usage == null ? TokenUsage.ZERO : usage;
    }

    public static ModelResponse text(String text, TokenUsage usage, String model) {
        return new ModelResponse(text, List.of(), usage, model);
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
