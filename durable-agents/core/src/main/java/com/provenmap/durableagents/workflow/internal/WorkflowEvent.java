package com.provenmap.durableagents.workflow.internal;

import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Events of a workflow instance. Each step's start is persisted before the step acts and its finish before the
 * next step runs, so a crash resumes at the last finished step. Inputs, results and the state document are in the
 * payload store; events carry ids and hashes.
 */
public sealed interface WorkflowEvent extends JsonSerializable {

    Instant at();

    record WorkflowStarted(String workflowId, int version, String inputRef, String inputHash, String stateRef,
                           String stateHash, String subjectId, WorkflowCommand.ParentRef parent,
                           Map<String, Overrides> agentOverrides, String startNode, Instant at, String startedBy,
                           String specRef) implements WorkflowEvent {}

    record StepStarted(String stepKey, String nodeId, String nodeType, String branch, int attempt, String inputRef,
                       String inputHash, String idempotencyKey, String taskId, Instant dueAt, Instant at)
            implements WorkflowEvent {}

    record StepFinished(String stepKey, String nodeId, String branch, String resultRef, String resultHash,
                        String stateRef, String stateHash, String next, boolean waitAtJoin, Instant at)
            implements WorkflowEvent {}

    record DecisionTaken(String stepKey, String nodeId, String branch, String next, int branchIndex,
                         boolean waitAtJoin, Instant at) implements WorkflowEvent {}

    record StepFailed(String stepKey, String nodeId, String branch, int attempt, String kind, String message,
                      boolean willRetry, Instant retryAt, String next, boolean waitAtJoin, Instant at)
            implements WorkflowEvent {}

    record StepOutcomeUnknown(String stepKey, String nodeId, String branch, String taskId, String detailsRef,
                              String reason, Instant at) implements WorkflowEvent {}

    record StepOutcomeResolved(String stepKey, Decision.Kind decision, String decidedBy, Instant at)
            implements WorkflowEvent {}

    /** A task node's task was offered to a participant; null participant means it waits in the role inbox. */
    record TaskAssigned(String stepKey, String participant, String reason, Instant at) implements WorkflowEvent {}

    /** The assignee declined (or went away); the task goes to the next candidate and never back to them. */
    record TaskDeclined(String stepKey, String participant, String reason, Instant at) implements WorkflowEvent {}

    /**
     * A plan node's planner wrote a plan that passed the checks. With approval it waits for a person;
     * otherwise {@link PlanAccepted} follows at once.
     */
    record PlanProposed(String stepKey, int planVersion, String planRef, String planHash, boolean needsApproval,
                        String plannerAgent, String plannerVersion, Instant at) implements WorkflowEvent {}

    /** The plan that runs. On recovery this plan is used; the planner is not asked again. */
    record PlanAccepted(String stepKey, int planVersion, String planRef, String planHash, String acceptedBy, Instant at)
            implements WorkflowEvent {}

    record PlanRejected(String stepKey, int planVersion, String rejectedBy, String reason, Instant at)
            implements WorkflowEvent {}

    /** The running plan failed and the node allows re-planning: the planner is asked for a plan for the rest. */
    record PlanFailed(String stepKey, int planVersion, String failure, Instant at) implements WorkflowEvent {}

    record HumanTaskEscalated(String stepKey, String role, Instant deadline, Instant at) implements WorkflowEvent {}

    record BranchesForked(String stepKey, String nodeId, String parentBranch, List<String> branches,
                          List<String> startNodes, String joinNode, Instant at) implements WorkflowEvent {}

    record BranchesJoined(String joinNode, String parentBranch, String next, Instant at) implements WorkflowEvent {}

    record WorkflowCompleted(String resultRef, String resultHash, Instant at) implements WorkflowEvent {}

    record WorkflowFailed(String kind, String message, String nodeId, List<String> compensations, Instant at)
            implements WorkflowEvent {}

    record CompensationFinished(List<String> errors, Instant at) implements WorkflowEvent {}

    record WorkflowCancelled(String by, String reason, Instant at) implements WorkflowEvent {}
}
