package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.json.SchemaValidator;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolDescriptor;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Answers MCP requests for a chosen set of tools: initialize, ping, tools/list and tools/call. Transport-neutral;
 * {@link McpHttpEndpoint} serves it over streamable HTTP and {@link McpStdioServer} over stdio.
 *
 * <p>Only the tools named in {@code exposed} are offered, and a caller sees and calls only the tools whose scope
 * they hold. Calls run the tool directly, as a domain command would be run by any other caller; they are not agent
 * turns, so agent approval rules do not apply. Put tools that need a person's approval behind a workflow instead.
 */
public final class McpServer {

    private final ToolRegistry tools;
    private final Set<String> exposed;
    private final String name;
    private final String version;

    public McpServer(ToolRegistry tools, List<String> exposed, String name, String version) {
        this.tools = tools;
        this.exposed = new LinkedHashSet<>(exposed);
        this.name = name;
        this.version = version;
        for (String t : exposed) {
            if (!tools.contains(t)) throw new IllegalArgumentException("No tool named " + t + " to expose");
        }
    }

    /**
     * Handles one JSON-RPC message (or a batch). Completes with the response, or empty for a notification.
     */
    public CompletionStage<Optional<JsonNode>> handle(JsonNode message, McpPrincipal caller) {
        if (message == null || !message.isObject()) {
            return CompletableFuture.completedFuture(Optional.of(McpProtocol.error(null, McpProtocol.INVALID_REQUEST,
                    "Expected a JSON-RPC message object")));
        }
        JsonNode id = message.get("id");
        String method = message.path("method").asText("");
        if (id == null) return CompletableFuture.completedFuture(Optional.empty()); // A notification.
        JsonNode params = message.path("params");
        CompletionStage<JsonNode> result = switch (method) {
            case "initialize" -> CompletableFuture.completedFuture(initialize(params));
            case "ping" -> CompletableFuture.completedFuture(Json.object());
            case "tools/list" -> CompletableFuture.completedFuture(list(caller));
            case "tools/call" -> call(params, caller);
            default -> CompletableFuture.failedFuture(new McpException(McpProtocol.METHOD_NOT_FOUND,
                    "Method not found: " + method));
        };
        return result.handle((r, err) -> {
            if (err == null) return Optional.of(McpProtocol.result(id, r));
            Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
            if (e instanceof McpException me) return Optional.of(McpProtocol.error(id, me.code(), me.getMessage()));
            return Optional.of(McpProtocol.error(id, McpProtocol.INTERNAL_ERROR, "Internal error"));
        });
    }

    private JsonNode initialize(JsonNode params) {
        String asked = params.path("protocolVersion").asText(McpProtocol.VERSION);
        ObjectNode r = Json.object().put("protocolVersion",
                Set.of("2025-06-18", "2025-03-26", "2024-11-05").contains(asked) ? asked : McpProtocol.VERSION);
        r.set("capabilities", Json.object().set("tools", Json.object().put("listChanged", false)));
        r.set("serverInfo", Json.object().put("name", name).put("version", version));
        return r;
    }

    private JsonNode list(McpPrincipal caller) {
        ArrayNode list = Json.mapper().createArrayNode();
        for (String n : exposed) {
            ToolDescriptor d = tools.get(n).orElseThrow().descriptor();
            if (!caller.mayCall(d.scope())) continue;
            ObjectNode t = Json.object().put("name", d.name()).put("description", d.description());
            t.set("inputSchema", d.inputSchema() == null ? Json.object().put("type", "object") : d.inputSchema());
            if (d.outputSchema() != null && "object".equals(d.outputSchema().path("type").asText())) {
                t.set("outputSchema", d.outputSchema());
            }
            t.set("annotations", Json.object().put("readOnlyHint", d.readOnly()).put("idempotentHint", d.idempotent())
                    .put("destructiveHint", !d.readOnly()));
            list.add(t);
        }
        return Json.object().set("tools", list);
    }

    private CompletionStage<JsonNode> call(JsonNode params, McpPrincipal caller) {
        String toolName = params.path("name").asText("");
        Optional<Tool> tool = exposed.contains(toolName) ? tools.get(toolName) : Optional.empty();
        if (tool.isEmpty() || !caller.mayCall(tool.get().descriptor().scope())) {
            // The same answer for unknown and forbidden tools, so callers cannot probe for tools they may not use.
            return CompletableFuture.failedFuture(new McpException(McpProtocol.INVALID_PARAMS, "Unknown tool: " + toolName));
        }
        JsonNode args = params.has("arguments") ? params.get("arguments") : Json.object();
        ToolDescriptor d = tool.get().descriptor();
        List<String> problems = d.inputSchema() == null ? List.of() : SchemaValidator.validate(d.inputSchema(), args);
        if (!problems.isEmpty()) return CompletableFuture.completedFuture(toolError("Invalid arguments: " + problems));
        String key = params.path("_meta").path(McpProtocol.IDEMPOTENCY_KEY_META).asText(null);
        ToolInvocation inv = new ToolInvocation(toolName, args, key == null ? "mcp/" + UUID.randomUUID() : key,
                "mcp:" + caller.name(), null);
        CompletionStage<JsonNode> run;
        try {
            run = tool.get().invoke(inv);
        } catch (RuntimeException e) {
            run = CompletableFuture.failedFuture(e);
        }
        return run.handle((value, err) -> {
            if (err == null) return toolResult(value);
            Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
            if (e instanceof ToolException te) return toolError(te.getMessage());
            return toolError("The tool failed");
        });
    }

    private static JsonNode toolResult(JsonNode value) {
        JsonNode v = value == null ? Json.object() : value;
        ObjectNode r = Json.object();
        r.set("content", Json.mapper().createArrayNode().add(Json.object().put("type", "text").put("text", Json.write(v))));
        if (v.isObject()) r.set("structuredContent", v);
        r.put("isError", false);
        return r;
    }

    private static JsonNode toolError(String message) {
        ObjectNode r = Json.object();
        r.set("content", Json.mapper().createArrayNode().add(Json.object().put("type", "text").put("text", message)));
        r.put("isError", true);
        return r;
    }
}
