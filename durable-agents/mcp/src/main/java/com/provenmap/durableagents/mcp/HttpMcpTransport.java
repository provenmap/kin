package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The MCP streamable HTTP transport: each message is a POST to the server's endpoint; the answer comes back as
 * JSON or as a server-sent event stream. The session id the server assigns on initialize is sent on later requests.
 */
public final class HttpMcpTransport implements McpTransport {

    private final URI endpoint;
    private final HttpClient http;
    private final Supplier<String> bearerToken;
    private final Duration timeout;
    private final AtomicLong ids = new AtomicLong();
    private volatile String sessionId;
    private volatile String protocolVersion;

    /**
     * @param bearerToken supplies the access token for the Authorization header, or null for none. The token is
     *                    only sent to {@code endpoint} and never logged.
     */
    public HttpMcpTransport(URI endpoint, Supplier<String> bearerToken, Duration timeout) {
        this.endpoint = endpoint;
        this.bearerToken = bearerToken;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public HttpMcpTransport(URI endpoint) {
        this(endpoint, null, Duration.ofSeconds(60));
    }

    void protocolVersion(String v) {
        this.protocolVersion = v;
    }

    @Override
    public CompletionStage<JsonNode> request(String method, JsonNode params) {
        long id = ids.incrementAndGet();
        return post(McpProtocol.request(id, method, params)).thenApply(resp -> {
            JsonNode message = findResponse(resp, id);
            if (message == null) {
                throw new McpException(McpProtocol.INTERNAL_ERROR, "No answer to " + method + " in the server's response");
            }
            if (message.has("error")) {
                JsonNode e = message.get("error");
                throw new McpException(e.path("code").asInt(), e.path("message").asText("MCP error"));
            }
            return message.path("result");
        });
    }

    @Override
    public CompletionStage<Void> notify(String method, JsonNode params) {
        return post(McpProtocol.notification(method, params)).thenApply(r -> null);
    }

    private CompletableFuture<HttpResponse<String>> post(JsonNode message) {
        HttpRequest.Builder b = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(message)));
        if (sessionId != null) b.header("Mcp-Session-Id", sessionId);
        if (protocolVersion != null) b.header("MCP-Protocol-Version", protocolVersion);
        String token = bearerToken == null ? null : bearerToken.get();
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
        return http.sendAsync(b.build(), HttpResponse.BodyHandlers.ofString())
                .handle((resp, err) -> {
                    if (err != null) throw new McpException("Could not reach the MCP server at " + endpoint, err);
                    resp.headers().firstValue("Mcp-Session-Id").ifPresent(s -> sessionId = s);
                    int code = resp.statusCode();
                    if (code == 401 || code == 403) {
                        throw new McpException(code, "The MCP server refused the credentials (HTTP " + code + ")");
                    }
                    if (code >= 400) throw new McpException(code, "The MCP server answered HTTP " + code);
                    return resp;
                });
    }

    /** The JSON-RPC response with the given id, from a JSON body or an event stream. */
    static JsonNode findResponse(HttpResponse<String> resp, long id) {
        String body = resp.body();
        if (body == null || body.isBlank()) return null;
        String type = resp.headers().firstValue("Content-Type").orElse("");
        if (type.startsWith("text/event-stream")) {
            StringBuilder data = new StringBuilder();
            for (String line : (body + "\n\n").split("\r?\n", -1)) {
                if (line.startsWith("data:")) {
                    data.append(line.substring(5).stripLeading());
                } else if (line.isEmpty() && !data.isEmpty()) {
                    JsonNode m = Json.parse(data.toString());
                    data.setLength(0);
                    JsonNode hit = match(m, id);
                    if (hit != null) return hit;
                }
            }
            return null;
        }
        return match(Json.parse(body), id);
    }

    private static JsonNode match(JsonNode m, long id) {
        if (m.isArray()) {
            for (JsonNode x : m) if (x.path("id").asLong(-1) == id) return x;
            return null;
        }
        return m.path("id").asLong(-1) == id ? m : null;
    }

    @Override
    public void close() {
        http.close();
    }
}
