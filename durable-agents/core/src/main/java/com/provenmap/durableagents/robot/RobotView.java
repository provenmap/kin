package com.provenmap.durableagents.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.time.Instant;

/**
 * A robot as its entity sees it now.
 *
 * @param stale   true after a restart until the next report: {@code state} is the last saved one
 * @param reports reports received since the entity started (not journaled)
 */
public record RobotView(String id, String type, JsonNode state, Instant stateAt, boolean stale, boolean online,
                        String taskId, String taskStatus, long reports) implements JsonSerializable {}
