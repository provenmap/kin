package com.provenmap.kin.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.internal.JsonSerializable;

/**
 * A robot's report about the task it holds. {@code DONE} finishes the workflow step; {@code FAULT} fails it with
 * {@code ROBOT_FAULT} so the node's retry can give the task to another robot; {@code FAILED} fails it for good.
 * {@code PROGRESS} is shown as activity and not recorded. {@code MILESTONE} is recorded by the robot's entity (the
 * last 20 of a task are kept) and handed to the workflow in the step's result as {@code milestones}.
 *
 * @param updateId the sender's id for this update, the same each time it is sent again; may be null. A milestone
 *                 with an id already recorded for the task is a repeat. Without an id, a milestone equal to the
 *                 one before it is a repeat.
 */
public record TaskUpdate(String taskId, Status status, JsonNode detail, String updateId) implements JsonSerializable {

    public TaskUpdate(String taskId, Status status, JsonNode detail) {
        this(taskId, status, detail, null);
    }

    public enum Status { PROGRESS, DONE, FAILED, FAULT, MILESTONE }
}
