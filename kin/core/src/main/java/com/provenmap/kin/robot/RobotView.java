package com.provenmap.kin.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.internal.JsonSerializable;

import java.time.Instant;
import java.util.List;

/**
 * A robot as its entity sees it now.
 *
 * @param stale   true after a restart until the next report: {@code state} is the last saved one
 * @param reports    reports received since the entity started (not journaled)
 * @param paused     true while an operator has paused the robot
 * @param milestones the recorded milestones of the task the robot holds, oldest first
 */
public record RobotView(String id, String type, JsonNode state, Instant stateAt, boolean stale, boolean online,
                        String taskId, String taskStatus, long reports, boolean paused, List<JsonNode> milestones)
        implements JsonSerializable {

    public RobotView {
        milestones = milestones == null ? List.of() : List.copyOf(milestones);
    }
}
