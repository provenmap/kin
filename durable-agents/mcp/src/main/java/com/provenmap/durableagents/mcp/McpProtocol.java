package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Json;

/** JSON-RPC 2.0 messages as the Model Context Protocol uses them. */
public final class McpProtocol {

    /** The protocol version this module speaks. */
    public static final String VERSION = "2025-06-18";

    /** Key in a tools/call request's {@code _meta} that carries the runtime's idempotency key. */
    public static final String IDEMPOTENCY_KEY_META = "com.provenmap.durableagents/idempotencyKey";

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    private McpProtocol() {}

    public static ObjectNode request(long id, String method, JsonNode params) {
        ObjectNode m = Json.object().put("jsonrpc", "2.0").put("id", id).put("method", method);
        if (params != null) m.set("params", params);
        return m;
    }

    public static ObjectNode notification(String method, JsonNode params) {
        ObjectNode m = Json.object().put("jsonrpc", "2.0").put("method", method);
        if (params != null) m.set("params", params);
        return m;
    }

    public static ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode m = Json.object().put("jsonrpc", "2.0");
        m.set("id", id);
        m.set("result", result);
        return m;
    }

    public static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode m = Json.object().put("jsonrpc", "2.0");
        m.set("id", id == null ? Json.mapper().nullNode() : id);
        m.set("error", Json.object().put("code", code).put("message", message));
        return m;
    }
}
