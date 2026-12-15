package io.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.agent.internal.AgentSessionEntity;
import io.durableagents.agent.internal.SessionCommand;
import io.durableagents.approval.Decision;
import io.durableagents.inbox.HumanTask;
import io.durableagents.inbox.PendingTask;
import io.durableagents.inbox.TaskIds;
import io.durableagents.inbox.TaskInboxEntity;
import io.durableagents.internal.Services;
import io.durableagents.workflow.internal.WorkflowCommand;
import io.durableagents.workflow.internal.WorkflowEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/** The human tasks waiting for a decision: approvals, proposals, unknown outcomes and workflow tasks. */
public final class Tasks {

    /** Whether a decision was accepted, and why not. */
    public record DecisionResult(boolean accepted, String message) {}

    private final Services svc;

    Tasks(Services svc) {
        this.svc = svc;
    }

    /** Open tasks for a role, or for every role when {@code role} is null, with their details. */
    public CompletionStage<List<PendingTask>> pending(String role) {
        return svc.sharding().entityRefFor(TaskInboxEntity.TYPE_KEY, TaskInboxEntity.ENTITY_ID)
                .<TaskInboxEntity.OpenTasks>ask(r -> new TaskInboxEntity.List_(role, r), svc.askTimeout)
                .thenCompose(open -> {
                    List<String> refs = new ArrayList<>();
                    for (HumanTask t : open.tasks()) if (t.detailsRef() != null) refs.add(t.detailsRef());
                    return svc.payloads.getAll(refs).thenApply((Map<String, JsonNode> details) -> {
                        List<PendingTask> out = new ArrayList<>();
                        for (HumanTask t : open.tasks()) out.add(new PendingTask(t, details.get(t.detailsRef())));
                        return out;
                    });
                });
    }

    /** Records a person's decision and sends it to the agent session or workflow that is waiting. */
    public CompletionStage<DecisionResult> decide(String taskId, Decision decision) {
        TaskIds.Parsed p = TaskIds.parse(taskId);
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
