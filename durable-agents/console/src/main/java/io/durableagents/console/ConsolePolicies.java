package io.durableagents.console;

import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.json.Json;
import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.Route;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Agents and policies: the console's control pages. */
final class ConsolePolicies extends AllDirectives {

    private final ConsoleApi api;

    ConsolePolicies(ConsoleApi api) {
        this.api = api;
    }

    Route routes(ConsoleApi.Caller c) {
        return reject();
    }

    /** Policy changes waiting for a second person's review. */
    CompletionStage<JsonNode> pendingReviews(ConsoleApi.Caller c) {
        return CompletableFuture.completedFuture(Json.mapper().createArrayNode());
    }
}
