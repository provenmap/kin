package com.provenmap.durableagents.model;

import java.util.List;

/**
 * One message in a model conversation.
 *
 * @param toolCalls  for an assistant message: the tool calls it asked for
 * @param toolCallId for a tool message: the call it answers
 * @param toolName   for a tool message: the tool that produced it
 */
public record ChatMessage(Role role, String content, List<ToolCallRequest> toolCalls, String toolCallId, String toolName) {

    public ChatMessage {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public static ChatMessage system(String content) {
        return new ChatMessage(Role.SYSTEM, content, List.of(), null, null);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage(Role.USER, content, List.of(), null, null);
    }

    public static ChatMessage assistant(String content, List<ToolCallRequest> toolCalls) {
        return new ChatMessage(Role.ASSISTANT, content, toolCalls, null, null);
    }

    public static ChatMessage toolResult(String toolCallId, String toolName, String content) {
        return new ChatMessage(Role.TOOL, content, List.of(), toolCallId, toolName);
    }
}
