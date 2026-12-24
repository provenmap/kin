package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The MCP stdio transport: starts the server as a child process and exchanges newline-delimited JSON-RPC
 * messages over its standard input and output. The child's standard error is passed through to ours.
 */
public final class StdioMcpTransport implements McpTransport {

    private final Process process;
    private final OutputStream stdin;
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final long timeoutMillis;

    public StdioMcpTransport(List<String> command, Map<String, String> environment, long timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
        try {
            ProcessBuilder pb = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
            if (environment != null) pb.environment().putAll(environment);
            this.process = pb.start();
        } catch (IOException e) {
            throw new McpException("Could not start the MCP server " + command, e);
        }
        this.stdin = process.getOutputStream();
        Thread reader = new Thread(this::readLoop, "mcp-stdio-" + process.pid());
        reader.setDaemon(true);
        reader.start();
    }

    public StdioMcpTransport(List<String> command) {
        this(command, null, 60_000);
    }

    private void readLoop() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode m;
                try {
                    m = Json.parse(line);
                } catch (RuntimeException e) {
                    continue; // Not a protocol message.
                }
                if (!m.has("id") || m.has("method")) continue; // Server requests and notifications are not used.
                CompletableFuture<JsonNode> f = pending.remove(m.get("id").asLong());
                if (f == null) continue;
                if (m.has("error")) {
                    JsonNode e = m.get("error");
                    f.completeExceptionally(new McpException(e.path("code").asInt(), e.path("message").asText("MCP error")));
                } else {
                    f.complete(m.path("result"));
                }
            }
        } catch (IOException ignored) {
            // The process ended.
        }
        McpException gone = new McpException(0, "The MCP server process ended");
        pending.values().forEach(f -> f.completeExceptionally(gone));
        pending.clear();
    }

    private synchronized void write(JsonNode message) throws IOException {
        stdin.write((Json.write(message) + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
    }

    @Override
    public CompletionStage<JsonNode> request(String method, JsonNode params) {
        long id = ids.incrementAndGet();
        CompletableFuture<JsonNode> f = new CompletableFuture<>();
        pending.put(id, f);
        try {
            write(McpProtocol.request(id, method, params));
        } catch (IOException e) {
            pending.remove(id);
            return CompletableFuture.failedFuture(new McpException("Could not write to the MCP server", e));
        }
        return f.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS).whenComplete((r, err) -> pending.remove(id));
    }

    @Override
    public CompletionStage<Void> notify(String method, JsonNode params) {
        try {
            write(McpProtocol.notification(method, params));
            return CompletableFuture.completedFuture(null);
        } catch (IOException e) {
            return CompletableFuture.failedFuture(new McpException("Could not write to the MCP server", e));
        }
    }

    @Override
    public void close() {
        try {
            stdin.close();
        } catch (IOException ignored) {
            // Already closed.
        }
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroy();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroy();
        }
    }
}
