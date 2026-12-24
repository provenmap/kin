package com.provenmap.durableagents.trigger;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.concurrent.CompletionStage;

/**
 * Feeds domain events into the runtime from a durable source: a queue, a change feed, or the application's own
 * journal through Pekko Projections. Redelivery is safe, because the waits and triggers it reaches are idempotent.
 * Started once per node by {@code DurableAgents.Builder.eventSource}.
 */
public interface EventSource {

    void start(Sink sink);

    default void stop() {}

    /** Where the source sends each event. The stage completes when the event has been delivered. */
    @FunctionalInterface
    interface Sink {
        CompletionStage<Integer> publish(String eventType, String correlationKey, JsonNode payload);
    }
}
