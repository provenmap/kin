package com.provenmap.durableagents.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

/**
 * A robot's report about the task it holds. {@code DONE} finishes the workflow step; {@code FAULT} fails it with
 * {@code ROBOT_FAULT} so the node's retry can give the task to another robot; {@code FAILED} fails it for good.
 */
public record TaskUpdate(String taskId, Status status, JsonNode detail) implements JsonSerializable {

    public enum Status { PROGRESS, DONE, FAILED, FAULT }
}
