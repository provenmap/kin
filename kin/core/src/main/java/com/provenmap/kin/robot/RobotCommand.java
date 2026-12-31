package com.provenmap.kin.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.internal.JsonSerializable;

/**
 * A command to one robot. {@code idempotencyKey} is the same each time the same command is sent again, so a
 * fleet manager that sees it twice acts once.
 */
public record RobotCommand(Kind kind, String robotId, String taskId, String idempotencyKey, String capability,
                           JsonNode input) implements JsonSerializable {

    /**
     * {@code PAUSE} asks the robot to hold its work and {@code RESUME} to go on; for both, {@code taskId} is the
     * task the robot holds, or null. {@code CANCEL} also tells a robot to forget a task the runtime has closed.
     */
    public enum Kind { ASSIGN, CANCEL, PAUSE, RESUME }
}
