package com.provenmap.durableagents.workflow;

import com.provenmap.durableagents.internal.JsonSerializable;

import java.time.Instant;
import java.util.List;

/** Where a workflow instance stands. Carries no payload text. */
public record WorkflowStatus(String instanceId, String workflowId, int version, Status status, List<Position> active,
                             List<Step> steps, String failureKind, String failure, Instant startedAt,
                             Instant finishedAt, String startedBy) implements JsonSerializable {

    public enum Status { NOT_STARTED, RUNNING, COMPENSATING, COMPLETED, FAILED, CANCELLED }

    public record Position(String branch, String nodeId, String stepKey, int attempt, String state)
            implements JsonSerializable {}

    public record Step(String stepKey, String nodeId, String type, String branch, String status, int attempt,
                       Instant startedAt, Instant finishedAt, String message) implements JsonSerializable {}

    public boolean finished() {
        return status == Status.COMPLETED || status == Status.FAILED || status == Status.CANCELLED;
    }
}
