package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Json;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * A client for one MCP server: initializes the session, lists the server's tools and calls them.
 *
 * <pre>{@code
 * McpClient client = McpClient.http(URI.create("http://localhost:3001/mcp")).connect().toCompletableFuture().join();
 * McpTools.registerAll(registry, client, "crm_");
 * }</pre>
 */
public final class McpClient implements AutoCloseable {

    /** A tool as the server describes it. */
    public record RemoteTool(String name, String title, String description, JsonNode inputSchema,
                             JsonNode outputSchema, boolean readOnlyHint, boolean idempotentHint,
                             boolean destructiveHint) {}

    private final McpTransport transport;
    private volatile JsonNode serverInfo;

    public McpClient(McpTransport transport) {
        this.transport = transport;
    }

    public static McpClient http(URI endpoint) {
        return new McpClient(new HttpMcpTransport(endpoint));
    }

    public static McpClient stdio(List<String> command) {
        return new McpClient(new StdioMcpTransport(command));
    }

    /** Runs the initialize handshake. Completes with this client. */
    public CompletionStage<McpClient> connect() {
        ObjectNode params = Json.object().put("protocolVersion", McpProtocol.VERSION);
        params.set("capabilities", Json.object());
        params.set("clientInfo", Json.object().put("name", "durable-agents").put("version", "0.1"));
        return transport.request("initialize", params).thenCompose(result -> {
            serverInfo = result;
            if (transport instanceof HttpMcpTransport h) {
                h.protocolVersion(result.path("protocolVersion").asText(McpProtocol.VERSION));
            }
            return transport.notify("notifications/initialized", null);
        }).thenApply(x -> this);
    }

    /** The server's answer to initialize: protocolVersion, capabilities and serverInfo. */
    public JsonNode serverInfo() {
        return serverInfo;
    }

    /** All tools, following pagination cursors. */
    public CompletionStage<List<RemoteTool>> listTools() {
        List<RemoteTool> out = new ArrayList<>();
        return page(null, out).thenApply(x -> out);
    }

    private CompletionStage<Void> page(String cursor, List<RemoteTool> out) {
        ObjectNode params = Json.object();
        if (cursor != null) params.put("cursor", cursor);
        return transport.request("tools/list", params).thenCompose(r -> {
            for (JsonNode t : r.path("tools")) {
                JsonNode a = t.path("annotations");
                out.add(new RemoteTool(t.path("name").asText(), t.path("title").asText(null),
                        t.path("description").asText(""), t.has("inputSchema") ? t.get("inputSchema") : Json.object().put("type", "object"),
                        t.get("outputSchema"), a.path("readOnlyHint").asBoolean(false),
                        a.path("idempotentHint").asBoolean(false), a.path("destructiveHint").asBoolean(true)));
            }
            String next = r.path("nextCursor").asText(null);
            return next == null || next.isBlank() ? CompletableFuture.completedFuture(null) : page(next, out);
        });
    }

    /**
     * Calls a tool. Completes with the raw result: {@code content}, optional {@code structuredContent} and
     * {@code isError}.
     */
    public CompletionStage<JsonNode> callTool(String name, JsonNode arguments, String idempotencyKey) {
        ObjectNode params = Json.object().put("name", name);
        params.set("arguments", arguments == null ? Json.object() : arguments);
        if (idempotencyKey != null) params.set("_meta", Json.object().put(McpProtocol.IDEMPOTENCY_KEY_META, idempotencyKey));
        return transport.request("tools/call", params);
    }

    public CompletionStage<JsonNode> ping() {
        return transport.request("ping", null);
    }

    @Override
    public void close() {
        transport.close();
    }
}
