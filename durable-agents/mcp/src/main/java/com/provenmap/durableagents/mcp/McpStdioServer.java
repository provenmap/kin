package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Serves an {@link McpServer} over stdio: one JSON-RPC message per line in, one per line out. The process's
 * environment is the only credential, so every call runs as {@code principal}.
 */
public final class McpStdioServer {

    private McpStdioServer() {}

    /** Blocks until {@code in} ends. */
    public static void serve(McpServer server, McpPrincipal principal, InputStream in, OutputStream out) throws IOException {
        PrintStream writer = new PrintStream(out, true, StandardCharsets.UTF_8);
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) continue;
            JsonNode message;
            try {
                message = Json.parse(line);
            } catch (RuntimeException e) {
                writer.println(Json.write(McpProtocol.error(null, McpProtocol.PARSE_ERROR, "Parse error")));
                continue;
            }
            Optional<JsonNode> answer = server.handle(message, principal).toCompletableFuture().join();
            answer.ifPresent(a -> {
                synchronized (writer) {
                    writer.println(Json.write(a));
                }
            });
        }
    }
}
