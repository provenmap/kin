package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.inbox.TaskIds;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.workflow.GraphSpec;
import com.provenmap.durableagents.workflow.GraphSpecs;
import com.provenmap.durableagents.workflow.PublishResult;
import com.provenmap.durableagents.workflow.SpecValidator;
import com.provenmap.durableagents.workflow.StartOptions;
import com.provenmap.durableagents.workflow.ValidationResult;
import com.provenmap.durableagents.workflow.WorkflowResult;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import com.provenmap.durableagents.workflow.internal.EventWaitEntity;
import com.provenmap.durableagents.workflow.internal.SpecEntity;
import com.provenmap.durableagents.workflow.internal.WorkflowCommand;
import com.provenmap.durableagents.workflow.internal.WorkflowEntity;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityRef;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Publishes graph specs and runs workflow instances. */
public final class Workflows {

    /** Thrown when a workflow cannot start, for example because its input does not match the input schema. */
    public static final class StartRefused extends RuntimeException {
        public StartRefused(String message) {
            super(message);
        }
    }

    private final Services svc;

    Workflows(Services svc) {
        this.svc = svc;
    }

    public SpecValidator validator() {
        return new SpecValidator(svc.expressions, svc.agents, svc.tools, svc.externalHandlers.keySet(), null);
    }

    public ValidationResult validate(JsonNode specJson) {
        return validator().validate(specJson);
    }

    /** Validates the spec and publishes it as the workflow's next version. New instances use it from then on. */
    public CompletionStage<PublishResult> publish(JsonNode specJson, String by) {
        ValidationResult v = validate(specJson);
        String id = specJson.path("id").asText(null);
        if (!v.valid()) return CompletableFuture.completedFuture(new PublishResult(id, 0, v));
        return svc.sharding().entityRefFor(SpecEntity.TYPE_KEY, id)
                .<SpecEntity.Published>ask(r -> new SpecEntity.Publish(specJson, by, r), svc.askTimeout)
                .thenApply(p -> new PublishResult(id, p.version(), v));
    }

    public CompletionStage<PublishResult> publish(GraphSpec spec, String by) {
        return publish(GraphSpecs.toJson(spec), by);
    }

    /** A published version, or the newest when {@code version} is null. */
    public CompletionStage<GraphSpec> spec(String workflowId, Integer version) {
        return svc.spec(workflowId, version);
    }

    /**
     * Starts an instance with a caller-chosen id. Starting an id that already exists changes nothing.
     * Returns the spec version the instance runs.
     */
    public CompletionStage<Integer> start(String workflowId, String instanceId, JsonNode input, StartOptions options) {
        return instance(instanceId).<WorkflowCommand.StartAck>ask(r -> new WorkflowCommand.Start(workflowId,
                        options.version(), input, options.subjectId(), null, options.agentOverrides(), r, options.startedBy(), null),
                        svc.askTimeout)
                .thenApply(ack -> {
                    if (!ack.accepted()) throw new StartRefused(ack.message());
                    return ack.version();
                });
    }

    public CompletionStage<WorkflowStatus> status(String instanceId) {
        return instance(instanceId).ask(WorkflowCommand.GetStatus::new, svc.askTimeout);
    }

    /** The instance's status, its result if completed, and its current state document. */
    public CompletionStage<WorkflowCommand.ResultReply> details(String instanceId) {
        return instance(instanceId).ask(WorkflowCommand.GetResult::new, svc.askTimeout);
    }

    /** Waits until the instance finishes, polling its status, and returns its result. */
    public CompletionStage<WorkflowResult> awaitResult(String instanceId, Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        CompletableFuture<WorkflowResult> out = new CompletableFuture<>();
        poll(instanceId, deadline, out);
        return out;
    }

    private void poll(String instanceId, Instant deadline, CompletableFuture<WorkflowResult> out) {
        details(instanceId).whenComplete((r, err) -> {
            if (err == null && r.status().finished()) {
                WorkflowStatus s = r.status();
                out.complete(new WorkflowResult(s.instanceId(), s.workflowId(), s.version(), s.status(), r.result(),
                        s.failureKind(), s.failure()));
                return;
            }
            if (Instant.now().isAfter(deadline)) {
                out.completeExceptionally(new TimeoutException("Workflow " + instanceId + " did not finish in time"
                        + (r == null ? "" : "; status " + r.status().status() + " at " + r.status().active())));
                return;
            }
            CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS).execute(() -> poll(instanceId, deadline, out));
        });
    }

    /** Reports that an external task finished. The task id is the one given to the handler. */
    public CompletionStage<Tasks.DecisionResult> completeExternalTask(String taskId, JsonNode result) {
        TaskIds.Parsed p = TaskIds.parse(taskId);
        return instance(p.entity()).<WorkflowCommand.Ack>ask(r -> new WorkflowCommand.ExternalTaskFinished(p.key(),
                result, null, r), svc.askTimeout).thenApply(a -> new Tasks.DecisionResult(a.accepted(), a.message()));
    }

    public CompletionStage<Tasks.DecisionResult> failExternalTask(String taskId, String error) {
        TaskIds.Parsed p = TaskIds.parse(taskId);
        return instance(p.entity()).<WorkflowCommand.Ack>ask(r -> new WorkflowCommand.ExternalTaskFinished(p.key(),
                null, error, r), svc.askTimeout).thenApply(a -> new Tasks.DecisionResult(a.accepted(), a.message()));
    }

    /**
     * Publishes a domain event to the workflow steps waiting for it, then to the event triggers for its type.
     * Returns how many steps were waiting. Publishing the same event again is safe: a trigger's instance id
     * comes from the event, so the second start finds the instance already started.
     */
    public CompletionStage<Integer> publishEvent(String eventType, String correlationKey, JsonNode payload) {
        return svc.sharding().entityRefFor(EventWaitEntity.TYPE_KEY, eventType + "|" + correlationKey)
                .<EventWaitEntity.Delivered>ask(r -> new EventWaitEntity.Publish(payload, r), svc.askTimeout)
                .thenCompose(d -> svc.triggers.onEvent(eventType, correlationKey, payload).thenApply(x -> d.waiters()));
    }

    /** The spec an instance runs: the published version it started on, or the plan it was given. */
    public CompletionStage<JsonNode> specOf(String instanceId) {
        return instance(instanceId).<WorkflowCommand.SpecJson>ask(WorkflowCommand.GetSpec::new, svc.askTimeout)
                .thenApply(WorkflowCommand.SpecJson::spec);
    }

    /** A schedule trigger's runs so far and when the next is due. */
    public CompletionStage<com.provenmap.durableagents.trigger.internal.ScheduleEntity.State> schedule(String triggerName) {
        return svc.sharding().entityRefFor(com.provenmap.durableagents.trigger.internal.ScheduleEntity.TYPE_KEY, triggerName)
                .ask(com.provenmap.durableagents.trigger.internal.ScheduleEntity.Get::new, svc.askTimeout);
    }

    public CompletionStage<Tasks.DecisionResult> cancel(String instanceId, String by, String reason) {
        return instance(instanceId).<WorkflowCommand.Ack>ask(r -> new WorkflowCommand.Cancel(by, reason, r), svc.askTimeout)
                .thenApply(a -> new Tasks.DecisionResult(a.accepted(), a.message()));
    }

    /** Makes the instance's entity throw, to show recovery. Only when {@code durable-agents.allow-simulated-crash = on}. */
    /** Stops a running or waiting step and starts it again now, as a new attempt. */
    public CompletionStage<Tasks.DecisionResult> retryStep(String instanceId, String stepKey, String by, String reason) {
        return svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, instanceId)
                .<WorkflowCommand.Ack>ask(r -> new WorkflowCommand.RetryStep(stepKey, by, reason, r), svc.askTimeout)
                .thenApply(a -> new Tasks.DecisionResult(a.accepted(), a.message()));
    }

    /** Stops a running or waiting step and finishes it with {@code output}, as if the step had produced it. */
    public CompletionStage<Tasks.DecisionResult> skipStep(String instanceId, String stepKey, JsonNode output, String by,
                                                          String reason) {
        return svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, instanceId)
                .<WorkflowCommand.Ack>ask(r -> new WorkflowCommand.SkipStep(stepKey, output, by, reason, r), svc.askTimeout)
                .thenApply(a -> new Tasks.DecisionResult(a.accepted(), a.message()));
    }

    public void simulateCrash(String instanceId) {
        instance(instanceId).tell(new WorkflowCommand.SimulateCrash());
    }

    EntityRef<WorkflowCommand> instance(String instanceId) {
        return svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, instanceId);
    }
}
