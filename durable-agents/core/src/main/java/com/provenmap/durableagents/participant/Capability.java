package com.provenmap.durableagents.participant;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

/**
 * Something a participant can do, with optional limits: {@code approve-refund} with {@code {"maxAmount": 500}}.
 * A task's {@code when} expression can read the limits as {@code limits.maxAmount}.
 */
public record Capability(String name, JsonNode limits) implements JsonSerializable {

    public Capability {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("A capability name is required");
    }

    public static Capability of(String name) {
        return new Capability(name, null);
    }

    public static Capability of(String name, JsonNode limits) {
        return new Capability(name, limits);
    }
}
