package com.provenmap.durableagents.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

/**
 * A command to one robot. {@code idempotencyKey} is the same each time the same command is sent again, so a
 * fleet manager that sees it twice acts once.
 */
public record RobotCommand(Kind kind, String robotId, String taskId, String idempotencyKey, String capability,
                           JsonNode input) implements JsonSerializable {

    public enum Kind { ASSIGN, CANCEL, PAUSE }
}
