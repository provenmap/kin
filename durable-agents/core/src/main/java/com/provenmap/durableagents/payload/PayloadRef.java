package com.provenmap.durableagents.payload;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;

import java.util.UUID;

/** A reference to a payload, with the hash of its content, as recorded in events. */
public record PayloadRef(String id, String hash) {

    public static PayloadRef of(JsonNode body) {
        return new PayloadRef(UUID.randomUUID().toString(), Json.hash(body));
    }

    public PayloadStore.Payload payload(String subjectId, JsonNode body) {
        return new PayloadStore.Payload(id, subjectId, body);
    }
}
