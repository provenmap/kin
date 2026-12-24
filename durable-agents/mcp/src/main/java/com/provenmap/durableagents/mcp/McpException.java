package com.provenmap.durableagents.mcp;

/** A JSON-RPC error from an MCP server, or a failure to reach it. */
public final class McpException extends RuntimeException {

    private final int code;

    public McpException(int code, String message) {
        super(message);
        this.code = code;
    }

    public McpException(String message, Throwable cause) {
        super(message, cause);
        this.code = 0;
    }

    /** The JSON-RPC error code, or 0 when the server could not be reached. */
    public int code() {
        return code;
    }
}
