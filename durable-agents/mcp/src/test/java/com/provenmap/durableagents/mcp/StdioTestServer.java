package com.provenmap.durableagents.mcp;

import com.provenmap.durableagents.tool.ToolRegistry;

import java.util.List;
import java.util.Set;

/** Started as a child process by the stdio test. */
public final class StdioTestServer {
    public static void main(String[] args) throws Exception {
        ToolRegistry tools = new ToolRegistry().registerAnnotated(new StoreTools());
        McpServer server = new McpServer(tools, List.of("product_info", "hold_stock"), "stdio-test", "1");
        McpStdioServer.serve(server, new McpPrincipal("local", Set.of("orders:write")), System.in, System.out);
    }
}
