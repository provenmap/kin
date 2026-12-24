package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.concurrent.CompletionStage;

/** Carries JSON-RPC messages to one MCP server. */
public interface McpTransport extends AutoCloseable {

    /** Sends a request and completes with its result, or fails with {@link McpException}. */
    CompletionStage<JsonNode> request(String method, JsonNode params);

    /** Sends a notification; no answer is expected. */
    CompletionStage<Void> notify(String method, JsonNode params);

    @Override
    void close();
}
