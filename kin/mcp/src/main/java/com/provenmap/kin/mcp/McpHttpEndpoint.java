package com.provenmap.kin.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.provenmap.kin.json.Json;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.RawHeader;
import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Serves an {@link McpServer} over MCP's streamable HTTP transport at {@code /mcp}. Answers are plain JSON
 * (the server never streams), which the transport allows. Every request needs a bearer token that the
 * {@link McpAuthorizer} accepts.
 */
public final class McpHttpEndpoint extends AllDirectives {

    /** The server that answers one caller, and who that caller is. */
    public record Caller(McpServer server, McpPrincipal principal) {}

    private final Function<String, Optional<Caller>> callers;

    public McpHttpEndpoint(McpServer server, McpAuthorizer authorizer) {
        this(token -> authorizer.authorize(token).map(p -> new Caller(server, p)));
    }

    private McpHttpEndpoint(Function<String, Optional<Caller>> callers) {
        this.callers = callers;
    }

    /**
     * An endpoint whose server depends on the caller, for tools that must know more about the caller than a
     * name and scopes. {@code callers} gets the bearer token of each request (null when there is none) and
     * returns the server to answer with, or empty to refuse the request with 401.
     */
    public static McpHttpEndpoint perCaller(Function<String, Optional<Caller>> callers) {
        return new McpHttpEndpoint(callers);
    }

    public Route route() {
        return path("mcp", () -> concat(
                post(() -> optionalHeaderValueByName("Authorization", auth ->
                        entity(Unmarshaller.entityToString(), body -> completeWithFuture(handle(auth, body)))))
                , get(() -> complete(StatusCodes.METHOD_NOT_ALLOWED))
                , delete(() -> complete(StatusCodes.OK))));
    }

    public CompletionStage<ServerBinding> bind(ActorSystem<?> system, String host, int port) {
        return Http.get(system).newServerAt(host, port).bind(route());
    }

    private CompletionStage<HttpResponse> handle(Optional<String> authorization, String body) {
        String token = authorization.filter(a -> a.regionMatches(true, 0, "Bearer ", 0, 7))
                .map(a -> a.substring(7).strip()).orElse(null);
        Optional<Caller> caller = callers.apply(token);
        if (caller.isEmpty()) {
            return CompletableFuture.completedFuture(HttpResponse.create().withStatus(StatusCodes.UNAUTHORIZED)
                    .addHeader(RawHeader.create("WWW-Authenticate", "Bearer")));
        }
        JsonNode message;
        try {
            message = Json.parse(body);
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(json(StatusCodes.BAD_REQUEST,
                    McpProtocol.error(null, McpProtocol.PARSE_ERROR, "Parse error"), null));
        }
        McpServer server = caller.get().server();
        McpPrincipal principal = caller.get().principal();
        boolean initialize = "initialize".equals(message.path("method").asText());
        String session = initialize ? UUID.randomUUID().toString() : null;
        if (message.isArray()) {
            List<CompletableFuture<Optional<JsonNode>>> all = new ArrayList<>();
            for (JsonNode m : message) all.add(server.handle(m, principal).toCompletableFuture());
            return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApply(x -> {
                ArrayNode out = Json.mapper().createArrayNode();
                for (var f : all) f.join().ifPresent(out::add);
                return out.isEmpty() ? HttpResponse.create().withStatus(StatusCodes.ACCEPTED) : json(StatusCodes.OK, out, null);
            });
        }
        return server.handle(message, principal).thenApply(r -> r
                .map(resp -> json(StatusCodes.OK, resp, session))
                .orElseGet(() -> HttpResponse.create().withStatus(StatusCodes.ACCEPTED)));
    }

    private static HttpResponse json(org.apache.pekko.http.javadsl.model.StatusCode status, JsonNode body, String session) {
        HttpResponse r = HttpResponse.create().withStatus(status).withEntity(ContentTypes.APPLICATION_JSON, Json.write(body));
        return session == null ? r : r.addHeader(RawHeader.create("Mcp-Session-Id", session));
    }
}
