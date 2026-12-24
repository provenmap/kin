package com.provenmap.durableagents.workflow.internal;

import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import com.provenmap.durableagents.workflow.internal.WorkflowEvent.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The state of one workflow instance, rebuilt from its events. A token marks where a branch of the workflow
 * stands; there is one token unless the workflow is inside a parallel node.
 */
public record WorkflowState(String instanceId, String workflowId, int version, String subjectId,
                            WorkflowCommand.ParentRef parent, Map<String, Overrides> agentOverrides,
                            WorkflowStatus.Status status, String inputRef, String stateRef, int stepSeq,
                            List<Token> tokens, List<ForkGroup> forks, List<StepRecord> steps,
                            List<String> compensationQueue, List<String> compensationErrors, String resultRef,
                            String failureKind, String failure, Instant startedAt, Instant finishedAt,
                            String startedBy, String specRef)
        implements JsonSerializable {

    public static final String MAIN = "main";
    public static final String COMPENSATION = "compensation";

    public enum TokenStatus { READY, STARTED, WAITING_RETRY, OUTCOME_UNKNOWN, WAITING_JOIN }

    /**
     * @param assignee    task nodes: the participant the task is offered to (null while waiting in a role inbox)
     * @param declined    task nodes: participants who declined, never offered the task again
     * @param phase       plan nodes: PLANNING, APPROVING or RUNNING
     * @param planRef     plan nodes: payload id of the accepted plan
     * @param planVersion plan nodes: 1 for the first plan, 2 after re-planning, and so on
     */
    public record Token(String branch, String stepKey, String nodeId, int attempt, TokenStatus status,
                        String inputRef, String taskId, Instant dueAt, Instant retryAt, boolean escalated,
                        String assignee, List<String> declined, String phase, String planRef, int planVersion)
            implements JsonSerializable {

        public Token {
            declined = declined == null ? List.of() : List.copyOf(declined);
        }

        public Token(String branch, String stepKey, String nodeId, int attempt, TokenStatus status, String inputRef,
                     String taskId, Instant dueAt, Instant retryAt, boolean escalated) {
            this(branch, stepKey, nodeId, attempt, status, inputRef, taskId, dueAt, retryAt, escalated, null, List.of(),
                    null, null, 0);
        }

        Token withAssignee(String who) {
            return new Token(branch, stepKey, nodeId, attempt, status, inputRef, taskId, dueAt, retryAt, escalated, who,
                    declined, phase, planRef, planVersion);
        }

        Token declinedBy(String who) {
            List<String> d = new ArrayList<>(declined);
            if (!d.contains(who)) d.add(who);
            return new Token(branch, stepKey, nodeId, attempt, status, inputRef, taskId, dueAt, retryAt, escalated, null,
                    d, phase, planRef, planVersion);
        }

        Token withPlan(String newPhase, String newPlanRef, int newVersion) {
            return new Token(branch, stepKey, nodeId, attempt, status, inputRef, taskId, dueAt, retryAt, escalated,
                    assignee, declined, newPhase, newPlanRef, newVersion);
        }
    }

    public record ForkGroup(String forkStepKey, String parentBranch, String joinNode, List<String> branches)
            implements JsonSerializable {}

    public record StepRecord(String stepKey, String nodeId, String type, String branch, String status, int attempt,
                             Instant startedAt, Instant finishedAt, String message) implements JsonSerializable {}

    public static WorkflowState empty(String instanceId) {
        return new WorkflowState(instanceId, null, 0, null, null, Map.of(), WorkflowStatus.Status.NOT_STARTED, null,
                null, 0, List.of(), List.of(), List.of(), List.of(), List.of(), null, null, null, null, null, null, null);
    }

    public boolean running() {
        return status == WorkflowStatus.Status.RUNNING || status == WorkflowStatus.Status.COMPENSATING;
    }

    public boolean finished() {
        return status == WorkflowStatus.Status.COMPLETED || status == WorkflowStatus.Status.FAILED
                || status == WorkflowStatus.Status.CANCELLED;
    }

    public Token token(String stepKey) {
        for (Token t : tokens) if (t.stepKey().equals(stepKey)) return t;
        return null;
    }

    public ForkGroup forkOf(String branch) {
        for (ForkGroup g : forks) if (g.branches().contains(branch)) return g;
        return null;
    }

    public Set<String> referencedPayloads() {
        Set<String> ids = new LinkedHashSet<>();
        if (inputRef != null) ids.add(inputRef);
        if (stateRef != null) ids.add(stateRef);
        if (resultRef != null) ids.add(resultRef);
        if (specRef != null) ids.add(specRef);
        for (Token t : tokens) {
            if (t.inputRef() != null) ids.add(t.inputRef());
            if (t.planRef() != null) ids.add(t.planRef());
        }
        return ids;
    }

    // ---- building blocks for the event handler ----

    private WorkflowState with(List<Token> newTokens, List<StepRecord> newSteps, int seq, String newStateRef) {
        return new WorkflowState(instanceId, workflowId, version, subjectId, parent, agentOverrides, status, inputRef,
                newStateRef, seq, newTokens, forks, newSteps, compensationQueue, compensationErrors, resultRef,
                failureKind, failure, startedAt, finishedAt, startedBy, specRef);
    }

    private List<Token> replace(Token old, Token neu) {
        List<Token> out = new ArrayList<>();
        for (Token t : tokens) {
            if (t == old) {
                if (neu != null) out.add(neu);
            } else {
                out.add(t);
            }
        }
        return out;
    }

    private List<StepRecord> updateStep(String stepKey, String newStatus, Instant finishedAt, String message) {
        List<StepRecord> out = new ArrayList<>(steps);
        for (int i = out.size() - 1; i >= 0; i--) {
            StepRecord r = out.get(i);
            if (r.stepKey().equals(stepKey)) {
                out.set(i, new StepRecord(r.stepKey(), r.nodeId(), r.type(), r.branch(), newStatus, r.attempt(),
                        r.startedAt(), finishedAt, message));
                break;
            }
        }
        return out;
    }

    private List<StepRecord> addStep(StepRecord r) {
        List<StepRecord> out = new ArrayList<>(steps);
        out.removeIf(s -> s.stepKey().equals(r.stepKey()));
        out.add(r);
        return out;
    }

    /** Moves a token on to {@code next}: waiting at a join, at a new step, or gone when next is null. */
    private Token advance(Token t, String next, boolean waitAtJoin, int seq) {
        if (next == null) return null;
        if (waitAtJoin) return new Token(t.branch(), t.stepKey(), next, 0, TokenStatus.WAITING_JOIN, null, null, null, null, false);
        return new Token(t.branch(), next + "#" + seq, next, 0, TokenStatus.READY, null, null, null, null, false);
    }

    public WorkflowState apply(WorkflowEvent event) {
        return switch (event) {
            case WorkflowStarted e -> new WorkflowState(instanceId, e.workflowId(), e.version(), e.subjectId(),
                    e.parent(), e.agentOverrides() == null ? Map.of() : e.agentOverrides(),
                    WorkflowStatus.Status.RUNNING, e.inputRef(), e.stateRef(), 1,
                    List.of(new Token(MAIN, e.startNode() + "#1", e.startNode(), 0, TokenStatus.READY, null, null, null,
                            null, false)),
                    List.of(), List.of(), List.of(), List.of(), null, null, null, e.at(), null, e.startedBy(), e.specRef());
            case StepStarted e -> {
                Token t = token(e.stepKey());
                Token nt = new Token(t.branch(), t.stepKey(), t.nodeId(), e.attempt(), TokenStatus.STARTED, e.inputRef(),
                        e.taskId(), e.dueAt(), null, false, null, t.declined(), t.phase(), t.planRef(), t.planVersion());
                yield with(replace(t, nt), addStep(new StepRecord(e.stepKey(), e.nodeId(), e.nodeType(), e.branch(),
                        "STARTED", e.attempt(), e.at(), null, null)), stepSeq, stateRef);
            }
            case StepFinished e -> {
                Token t = token(e.stepKey());
                int seq = stepSeq + 1;
                List<StepRecord> st = updateStep(e.stepKey(), "FINISHED", e.at(), null);
                Token nt = t == null ? null : advance(t, e.next(), e.waitAtJoin(), seq);
                WorkflowState ns = with(t == null ? tokens : replace(t, nt), st, seq, e.stateRef());
                if (COMPENSATION.equals(e.branch()) && e.next() != null && !compensationQueue.isEmpty()) {
                    ns = ns.withCompensationQueue(compensationQueue.subList(1, compensationQueue.size()));
                }
                yield ns;
            }
            case DecisionTaken e -> {
                Token t = token(e.stepKey());
                int seq = stepSeq + 1;
                List<StepRecord> st = addStep(new StepRecord(e.stepKey(), e.nodeId(), "decision", e.branch(),
                        "FINISHED", 0, e.at(), e.at(), "next: " + e.next()));
                yield with(replace(t, advance(t, e.next(), e.waitAtJoin(), seq)), st, seq, stateRef);
            }
            case StepFailed e -> {
                Token t = token(e.stepKey());
                if (e.willRetry()) {
                    Token nt = new Token(t.branch(), t.stepKey(), t.nodeId(), t.attempt() + 1, TokenStatus.WAITING_RETRY,
                            t.inputRef(), t.taskId(), null, e.retryAt(), false, null, t.declined(), t.phase(), t.planRef(),
                            t.planVersion());
                    yield with(replace(t, nt), updateStep(e.stepKey(), "RETRYING", null, e.kind() + ": " + e.message()),
                            stepSeq, stateRef);
                }
                int seq = stepSeq + 1;
                List<StepRecord> st = updateStep(e.stepKey(), "FAILED", e.at(), e.kind() + ": " + e.message());
                WorkflowState ns = with(t == null ? tokens : replace(t, advance(t, e.next(), e.waitAtJoin(), seq)), st,
                        seq, stateRef);
                if (COMPENSATION.equals(e.branch())) {
                    List<String> errs = new ArrayList<>(compensationErrors);
                    errs.add(e.nodeId() + ": " + e.message());
                    ns = ns.withCompensationErrors(errs);
                    if (e.next() != null && !compensationQueue.isEmpty()) {
                        ns = ns.withCompensationQueue(compensationQueue.subList(1, compensationQueue.size()));
                    }
                }
                yield ns;
            }
            case StepOutcomeUnknown e -> {
                Token t = token(e.stepKey());
                Token nt = new Token(t.branch(), t.stepKey(), t.nodeId(), t.attempt(), TokenStatus.OUTCOME_UNKNOWN,
                        t.inputRef(), e.taskId(), null, null, false);
                yield with(replace(t, nt), updateStep(e.stepKey(), "OUTCOME_UNKNOWN", null, e.reason()), stepSeq, stateRef);
            }
            case StepOutcomeResolved e -> {
                Token t = token(e.stepKey());
                if (e.decision() == com.provenmap.durableagents.approval.Decision.Kind.RETRY) {
                    Token nt = new Token(t.branch(), t.stepKey(), t.nodeId(), t.attempt() + 1, TokenStatus.WAITING_RETRY,
                            t.inputRef(), t.taskId(), null, e.at(), false);
                    yield with(replace(t, nt), updateStep(e.stepKey(), "RETRYING", null, "retry by " + e.decidedBy()),
                            stepSeq, stateRef);
                }
                yield this; // MARK_DONE and FAIL are followed by StepFinished or StepFailed
            }
            case TaskAssigned e -> {
                Token t = token(e.stepKey());
                yield with(replace(t, t.withAssignee(e.participant())), steps, stepSeq, stateRef);
            }
            case TaskDeclined e -> {
                Token t = token(e.stepKey());
                yield with(replace(t, t.declinedBy(e.participant())), steps, stepSeq, stateRef);
            }
            case PlanProposed e -> {
                Token t = token(e.stepKey());
                yield with(replace(t, t.withPlan(e.needsApproval() ? "APPROVING" : "PLANNED", e.planRef(), e.planVersion())),
                        updateStep(e.stepKey(), "STARTED", null, "plan v" + e.planVersion() + " proposed"), stepSeq, stateRef);
            }
            case PlanAccepted e -> {
                Token t = token(e.stepKey());
                yield with(replace(t, t.withPlan("RUNNING", e.planRef(), e.planVersion())),
                        updateStep(e.stepKey(), "STARTED", null, "plan v" + e.planVersion() + " running"), stepSeq, stateRef);
            }
            case PlanRejected e -> {
                Token t = token(e.stepKey());
                yield with(replace(t, t.withPlan("PLANNING#" + (planAttempts(t) + 1), t.planRef(), t.planVersion())),
                        updateStep(e.stepKey(), "STARTED", null, "plan rejected by " + e.rejectedBy() + ": " + e.reason()),
                        stepSeq, stateRef);
            }
            case PlanFailed e -> {
                Token t = token(e.stepKey());
                yield with(replace(t, t.withPlan("PLANNING#0", t.planRef(), t.planVersion())),
                        updateStep(e.stepKey(), "STARTED", null, "plan v" + e.planVersion() + " failed, re-planning: " + e.failure()),
                        stepSeq, stateRef);
            }
            case HumanTaskEscalated e -> {
                Token t = token(e.stepKey());
                Token nt = new Token(t.branch(), t.stepKey(), t.nodeId(), t.attempt(), t.status(), t.inputRef(),
                        t.taskId(), e.deadline(), null, true, null, t.declined(), t.phase(), t.planRef(), t.planVersion());
                yield with(replace(t, nt), steps, stepSeq, stateRef);
            }
            case BranchesForked e -> {
                Token t = token(e.stepKey());
                int seq = stepSeq;
                List<Token> out = new ArrayList<>(replace(t, null));
                for (int i = 0; i < e.branches().size(); i++) {
                    seq++;
                    out.add(new Token(e.branches().get(i), e.startNodes().get(i) + "#" + seq, e.startNodes().get(i), 0,
                            TokenStatus.READY, null, null, null, null, false));
                }
                List<ForkGroup> fg = new ArrayList<>(forks);
                fg.add(new ForkGroup(e.stepKey(), e.parentBranch(), e.joinNode(), e.branches()));
                List<StepRecord> st = addStep(new StepRecord(e.stepKey(), e.nodeId(), "parallel", e.parentBranch(),
                        "FINISHED", 0, e.at(), e.at(), e.branches().size() + " branches"));
                yield new WorkflowState(instanceId, workflowId, version, subjectId, parent, agentOverrides, status,
                        inputRef, stateRef, seq, out, fg, st, compensationQueue, compensationErrors, resultRef,
                        failureKind, failure, startedAt, finishedAt, startedBy, specRef);
            }
            case BranchesJoined e -> {
                ForkGroup g = null;
                for (ForkGroup f : forks) if (f.joinNode().equals(e.joinNode()) && f.parentBranch().equals(e.parentBranch())) g = f;
                List<Token> out = new ArrayList<>();
                for (Token t : tokens) if (g == null || !g.branches().contains(t.branch())) out.add(t);
                int seq = stepSeq + 1;
                if (e.next() != null) {
                    out.add(new Token(e.parentBranch(), e.next() + "#" + seq, e.next(), 0, TokenStatus.READY, null, null,
                            null, null, false));
                }
                List<ForkGroup> fg = new ArrayList<>(forks);
                if (g != null) fg.remove(g);
                yield new WorkflowState(instanceId, workflowId, version, subjectId, parent, agentOverrides, status,
                        inputRef, stateRef, seq, out, fg, steps, compensationQueue, compensationErrors, resultRef,
                        failureKind, failure, startedAt, finishedAt, startedBy, specRef);
            }
            case WorkflowCompleted e -> new WorkflowState(instanceId, workflowId, version, subjectId, parent,
                    agentOverrides, WorkflowStatus.Status.COMPLETED, inputRef, stateRef, stepSeq, List.of(), List.of(),
                    steps, List.of(), compensationErrors, e.resultRef(), null, null, startedAt, e.at(), startedBy, specRef);
            case WorkflowFailed e -> {
                if (e.compensations() == null || e.compensations().isEmpty()) {
                    yield new WorkflowState(instanceId, workflowId, version, subjectId, parent, agentOverrides,
                            WorkflowStatus.Status.FAILED, inputRef, stateRef, stepSeq, List.of(), List.of(), steps,
                            List.of(), compensationErrors, null, e.kind(), e.message(), startedAt, e.at(), startedBy, specRef);
                }
                int seq = stepSeq + 1;
                String first = e.compensations().get(0);
                yield new WorkflowState(instanceId, workflowId, version, subjectId, parent, agentOverrides,
                        WorkflowStatus.Status.COMPENSATING, inputRef, stateRef, seq,
                        List.of(new Token(COMPENSATION, first + "#" + seq, first, 0, TokenStatus.READY, null, null, null,
                                null, false)),
                        List.of(), steps, List.copyOf(e.compensations().subList(1, e.compensations().size())),
                        compensationErrors, null, e.kind(), e.message(), startedAt, null, startedBy, specRef);
            }
            case CompensationFinished e -> new WorkflowState(instanceId, workflowId, version, subjectId, parent,
                    agentOverrides, WorkflowStatus.Status.FAILED, inputRef, stateRef, stepSeq, List.of(), List.of(),
                    steps, List.of(), e.errors(), null, failureKind, failure, startedAt, e.at(), startedBy, specRef);
            case WorkflowCancelled e -> new WorkflowState(instanceId, workflowId, version, subjectId, parent,
                    agentOverrides, WorkflowStatus.Status.CANCELLED, inputRef, stateRef, stepSeq, List.of(), List.of(),
                    steps, List.of(), compensationErrors, null, "CANCELLED", "Cancelled by " + e.by()
                    + (e.reason() == null ? "" : ": " + e.reason()), startedAt, e.at(), startedBy, specRef);
        };
    }

    /** How many plans were rejected since the last accepted plan or failure: the number after "PLANNING#". */
    public static int planAttempts(Token t) {
        String p = t.phase();
        if (p == null || !p.startsWith("PLANNING#")) return 0;
        return Integer.parseInt(p.substring("PLANNING#".length()));
    }

    private WorkflowState withCompensationQueue(List<String> q) {
        return new WorkflowState(instanceId, workflowId, version, subjectId, parent, agentOverrides, status, inputRef,
                stateRef, stepSeq, tokens, forks, steps, List.copyOf(q), compensationErrors, resultRef, failureKind,
                failure, startedAt, finishedAt, startedBy, specRef);
    }

    private WorkflowState withCompensationErrors(List<String> errs) {
        return new WorkflowState(instanceId, workflowId, version, subjectId, parent, agentOverrides, status, inputRef,
                stateRef, stepSeq, tokens, forks, steps, compensationQueue, List.copyOf(errs), resultRef, failureKind,
                failure, startedAt, finishedAt, startedBy, specRef);
    }

    public WorkflowStatus toStatus() {
        List<WorkflowStatus.Position> pos = new ArrayList<>();
        for (Token t : tokens) pos.add(new WorkflowStatus.Position(t.branch(), t.nodeId(), t.stepKey(), t.attempt(),
                t.status().name()));
        List<WorkflowStatus.Step> st = new ArrayList<>();
        for (StepRecord r : steps) st.add(new WorkflowStatus.Step(r.stepKey(), r.nodeId(), r.type(), r.branch(),
                r.status(), r.attempt(), r.startedAt(), r.finishedAt(), r.message()));
        return new WorkflowStatus(instanceId, workflowId, version, status, pos, st, failureKind, failure, startedAt,
                finishedAt, startedBy);
    }
}
