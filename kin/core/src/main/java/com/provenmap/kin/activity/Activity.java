package com.provenmap.kin.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.internal.JsonSerializable;

import java.time.Instant;

/**
 * A short notice that something happened, published to every node for the dev viewer.
 * It carries ids, names, counts and costs only, never payload text.
 *
 * @param entityType {@code session}, {@code workflow}, {@code inbox} or {@code node}
 * @param kind       the event name, or {@code EntityStarted} / {@code EntityStopped}
 */
public record Activity(Instant at, String node, String entityType, String entityId, String kind, JsonNode data)
        implements JsonSerializable {}
