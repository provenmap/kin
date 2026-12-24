package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolDescriptor;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Predicate;

/**
 * Offers an MCP server's tools to agents and workflows. The server's readOnlyHint and idempotentHint become the
 * tool's read-only and idempotent flags, which decide approval and crash recovery, so only trust hints from servers
 * you trust. The runtime's idempotency key is sent in the call's {@code _meta}.
 */
public final class McpTools {

    private McpTools() {}

    /** Registers every tool of the server, named {@code prefix + name}. Returns the registered tools. */
    public static CompletionStage<List<Tool>> registerAll(ToolRegistry registry, McpClient client, String prefix) {
        return register(registry, client, prefix, t -> true);
    }

    public static CompletionStage<List<Tool>> register(ToolRegistry registry, McpClient client, String prefix,
                                                       Predicate<McpClient.RemoteTool> which) {
        return client.listTools().thenApply(remote -> {
            List<Tool> out = new ArrayList<>();
            for (McpClient.RemoteTool r : remote) {
                if (!which.test(r)) continue;
                Tool t = wrap(client, r, prefix);
                registry.register(t);
                out.add(t);
            }
            return out;
        });
    }

    public static Tool wrap(McpClient client, McpClient.RemoteTool remote, String prefix) {
        String name = ((prefix == null ? "" : prefix) + remote.name()).replaceAll("[^A-Za-z0-9_-]", "_");
        ToolDescriptor d = new ToolDescriptor(name, remote.description(), remote.inputSchema(), remote.outputSchema(),
                remote.readOnlyHint(), remote.idempotentHint() || remote.readOnlyHint(), null);
        return new Tool() {
            @Override
            public ToolDescriptor descriptor() {
                return d;
            }

            @Override
            public CompletionStage<JsonNode> invoke(ToolInvocation inv) {
                return client.callTool(remote.name(), inv.arguments(), inv.idempotencyKey())
                        .handle((result, err) -> {
                            if (err != null) {
                                Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                                if (e instanceof McpException me && me.code() == McpProtocol.INVALID_PARAMS) {
                                    throw ToolException.rejected(me.getMessage());
                                }
                                throw new ToolException(ToolException.Kind.TRANSIENT, "MCP call failed: " + e.getMessage(), e);
                            }
                            JsonNode value = resultValue(result);
                            if (result.path("isError").asBoolean(false)) {
                                throw new ToolException(ToolException.Kind.FATAL, value.isTextual() ? value.asText()
                                        : value.path("text").asText(Json.write(value)));
                            }
                            return value;
                        });
            }
        };
    }

    /** structuredContent if present; else the text content, parsed when it is JSON; else the content list. */
    static JsonNode resultValue(JsonNode result) {
        if (result.has("structuredContent")) return result.get("structuredContent");
        JsonNode content = result.path("content");
        StringBuilder text = new StringBuilder();
        int texts = 0;
        for (JsonNode c : content) {
            if ("text".equals(c.path("type").asText())) {
                if (texts++ > 0) text.append('\n');
                text.append(c.path("text").asText());
            }
        }
        if (texts == content.size() && texts > 0) {
            String s = text.toString().strip();
            if (s.startsWith("{") || s.startsWith("[")) {
                try {
                    return Json.parse(s);
                } catch (RuntimeException ignored) {
                    // Not JSON after all.
                }
            }
            return Json.object().put("text", s);
        }
        return Json.object().set("content", content);
    }
}
