package com.provenmap.durableagents.tool;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.concurrent.CompletionStage;

/**
 * A function the model may call. Java methods ({@link AgentTool}), gRPC tool services and MCP tools
 * all implement this interface, so the model sees them the same way.
 * A tool that changes state should call a domain command, so the domain's own rules apply.
 */
public interface Tool {

    ToolDescriptor descriptor();

    /** Runs the tool. Fails with {@link ToolException} to say how the failure should be handled. */
    CompletionStage<JsonNode> invoke(ToolInvocation invocation);
}
