package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.internal.AgentSessionEntity;
import com.provenmap.durableagents.agent.internal.SessionCommand;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.inbox.HumanTask;
import com.provenmap.durableagents.inbox.InboxIndexEntity;
import com.provenmap.durableagents.inbox.Inboxes;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.inbox.TaskEntity;
import com.provenmap.durableagents.inbox.TaskIds;
import com.provenmap.durableagents.inbox.TaskInboxEntity;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.workflow.internal.WorkflowCommand;
import com.provenmap.durableagents.workflow.internal.WorkflowEntity;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** The human tasks waiting for a decision: approvals, proposals, unknown outcomes and workflow tasks. */
public final class Tasks {

    /** Whether a decision was accepted, and why not. */
    public record DecisionResult(boolean accepted, String message) {}

    private final Services svc;

    Tasks(Services svc) {
        this.svc = svc;
    }

    /**
     * Open tasks waiting in a role's inbox, or in every inbox when {@code role} is null, with their details.
     * Tasks offered to a participant are in that participant's inbox: see {@link #pendingFor}.
     */
    public CompletionStage<List<PendingTask>> pending(String role) {
        if (role != null) return withDetails(inbox(Inboxes.role(role)));
        return svc.sharding().entityRefFor(InboxIndexEntity.TYPE_KEY, InboxIndexEntity.ENTITY_ID)
                .<InboxIndexEntity.InboxIds>ask(InboxIndexEntity.List_::new, svc.askTimeout)
                .thenCompose(ids -> {
                    List<CompletableFuture<List<HumanTask>>> all = new ArrayList<>();
                    for (String id : ids.ids()) all.add(inbox(id).toCompletableFuture());
                    return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApply(v -> {
                        Map<String, HumanTask> byId = new LinkedHashMap<>();
                        for (CompletableFuture<List<HumanTask>> f : all) for (HumanTask t : f.join()) byId.put(t.taskId(), t);
                        List<HumanTask> out = new ArrayList<>(byId.values());
                        out.sort(Comparator.comparing(HumanTask::createdAt, Comparator.nullsLast(Comparator.naturalOrder())));
                        return out;
                    });
                })
                .thenCompose(list -> withDetails(CompletableFuture.completedFuture(list)));
    }

    /** Open tasks offered to one participant, including tasks delegated to them. */
    public CompletionStage<List<PendingTask>> pendingFor(ParticipantId participant) {
        return withDetails(inbox(Inboxes.of(participant)));
    }

    /** The task's current state: where it waits, who holds it, whether it is open. */
    public CompletionStage<TaskEntity.State> get(String taskId) {
        return svc.sharding().entityRefFor(TaskEntity.TYPE_KEY, taskId)
                .ask(TaskEntity.Get::new, svc.askTimeout);
    }

    /**
     * Moves an open task to a person ({@code to}), or back to a role's inbox ({@code role}, or the task's own role
     * when both are null). A task given to an agent or robot is moved by retrying its workflow step instead.
     */
    public CompletionStage<DecisionResult> reassign(String taskId, String role, ParticipantId to) {
        return get(taskId).thenApply(st -> {
            if (st.task() == null || !st.open()) return new DecisionResult(false, "Task " + taskId + " is not open");
            if (to != null && to.kind() != ParticipantId.Kind.PERSON) {
                return new DecisionResult(false, "Tasks can be reassigned to people only");
            }
            svc.sharding().entityRefFor(TaskEntity.TYPE_KEY, taskId)
                    .tell(new TaskEntity.Reassign(role, to, st.task().deadline()));
            return new DecisionResult(true, "Task " + taskId + " moved to "
                    + (to != null ? to : "the " + (role != null ? role : st.task().role()) + " inbox"));
        });
    }

    private CompletionStage<List<HumanTask>> inbox(String inboxId) {
        return svc.sharding().entityRefFor(TaskInboxEntity.TYPE_KEY, inboxId)
                .<TaskInboxEntity.OpenTasks>ask(TaskInboxEntity.List_::new, svc.askTimeout)
                .thenApply(TaskInboxEntity.OpenTasks::tasks);
    }

    private CompletionStage<List<PendingTask>> withDetails(CompletionStage<List<HumanTask>> tasks) {
        return tasks.thenCompose(open -> {
            List<String> refs = new ArrayList<>();
            for (HumanTask t : open) if (t.detailsRef() != null) refs.add(t.detailsRef());
            return svc.payloads.getAll(refs).thenApply((Map<String, JsonNode> details) -> {
                List<PendingTask> out = new ArrayList<>();
                for (HumanTask t : open) out.add(new PendingTask(t, details.get(t.detailsRef())));
                return out;
            });
        });
    }

    /**
     * The assignee turns a task node's task down. It goes to the next candidate and never back to them.
     * Only workflow task nodes can be declined.
     */
    public CompletionStage<DecisionResult> decline(String taskId, String by, String reason) {
        TaskIds.Parsed p = TaskIds.parse(taskId);
        if (p.target() != TaskIds.Target.WORKFLOW) {
            return CompletableFuture.completedFuture(new DecisionResult(false, "Only workflow task nodes can be declined"));
        }
        return svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, p.entity())
                .<WorkflowCommand.Ack>ask(r -> new WorkflowCommand.DeclineTask(p.key(), by, reason, r), svc.askTimeout)
                .thenApply(a -> new DecisionResult(a.accepted(), a.message()));
    }

    /** The assignee (or their delegate) takes the task. Only recorded; the task stays open until decided. */
    public CompletionStage<DecisionResult> accept(String taskId, String by) {
        return svc.sharding().entityRefFor(TaskEntity.TYPE_KEY, taskId)
                .<TaskEntity.Ack>ask(r -> new TaskEntity.Accept(by, r), svc.askTimeout)
                .thenApply(a -> new DecisionResult(a.accepted(), a.message()));
    }

    /** The assignee passes the task to someone else, who can then decide it. */
    public CompletionStage<DecisionResult> delegate(String taskId, String by, ParticipantId to) {
        return svc.sharding().entityRefFor(TaskEntity.TYPE_KEY, taskId)
                .<TaskEntity.Ack>ask(r -> new TaskEntity.Delegate(by, to, r), svc.askTimeout)
                .thenApply(a -> new DecisionResult(a.accepted(), a.message()));
    }

    /** Records a person's decision and sends it to the agent session or workflow that is waiting. */
    public CompletionStage<DecisionResult> decide(String taskId, Decision decision) {
        TaskIds.Parsed p = TaskIds.parse(taskId);
        return svc.sharding().entityRefFor(TaskEntity.TYPE_KEY, taskId)
                .<TaskEntity.Ack>ask(r -> new TaskEntity.CheckDecider(decision.decidedBy(), r), svc.askTimeout)
                .thenCompose(check -> check.accepted()
                        ? send(p, decision)
                        : CompletableFuture.completedFuture(new DecisionResult(false, check.message())));
    }

    private CompletionStage<DecisionResult> send(TaskIds.Parsed p, Decision decision) {
        if (p.target() == TaskIds.Target.SESSION) {
            return svc.sharding().entityRefFor(AgentSessionEntity.TYPE_KEY, p.entity())
                    .<SessionCommand.DecisionAck>ask(r -> new SessionCommand.Decide(p.key(), decision, r), svc.askTimeout)
                    .thenApply(a -> new DecisionResult(a.accepted(), a.message()));
        }
        return svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, p.entity())
                .<WorkflowCommand.Ack>ask(r -> new WorkflowCommand.CompleteTask(p.key(), decision, r), svc.askTimeout)
                .thenApply(a -> new DecisionResult(a.accepted(), a.message()));
    }
}
