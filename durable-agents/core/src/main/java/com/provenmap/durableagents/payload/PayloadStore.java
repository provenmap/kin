package com.provenmap.durableagents.payload;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Holds the free text that can contain personal data: prompts, model responses, tool inputs and outputs,
 * workflow state documents. Events hold only a reference and a hash (durability rule 7).
 * Erasing a subject deletes its rows and leaves the journal untouched.
 *
 * <p>The in-memory store serves single-JVM use; {@code durable-agents-postgres} provides the shared store a
 * cluster needs.
 */
public interface PayloadStore {

    /** A payload to write. {@code id} is chosen by the caller so it can be recorded in an event. */
    record Payload(String id, String subjectId, JsonNode body) {}

    CompletionStage<Void> putAll(Collection<Payload> payloads);

    /** Returns the payload, or empty when it never existed or was erased. */
    CompletionStage<Optional<JsonNode>> get(String id);

    /** Returns the payloads found; erased or unknown ids are left out. */
    CompletionStage<Map<String, JsonNode>> getAll(Collection<String> ids);

    /** Deletes every payload of the subject. Returns how many were deleted. */
    CompletionStage<Integer> eraseSubject(String subjectId);

    /** How many payloads the subject has: what {@link #eraseSubject} would delete. -1 when the store cannot tell. */
    default CompletionStage<Integer> countSubject(String subjectId) {
        return java.util.concurrent.CompletableFuture.completedFuture(-1);
    }
}
