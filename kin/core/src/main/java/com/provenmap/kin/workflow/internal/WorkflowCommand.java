package com.provenmap.kin.workflow.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.agent.Overrides;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.internal.JsonSerializable;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.payload.PayloadStore;
import com.provenmap.kin.workflow.GraphSpec;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import org.apache.pekko.actor.typed.ActorRef;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Messages a workflow instance accepts. The ones after the first block are sent only by the entity to itself. */
public sealed interface WorkflowCommand extends JsonSerializable {

    record ParentRef(String instanceId, String stepKey, int attempt) implements JsonSerializable {}

    /** Starts the instance. Starting an instance that already exists is accepted and changes nothing. */
    /**
     * @param startedBy who started it, for example {@code trigger:parcel-received}; null for a direct call
     * @param inlineSpec a spec to run instead of a published one (plan nodes); {@code workflowId} names it
     */
    record Start(String workflowId, Integer version, JsonNode input, String subjectId, ParentRef parent,
                 Map<String, Overrides> agentOverrides, ActorRef<StartAck> replyTo, String startedBy,
                 JsonNode inlineSpec) implements WorkflowCommand {

        public Start {
            inlineSpec = Json.orNull(inlineSpec);
        }

        public Start(String workflowId, Integer version, JsonNode input, String subjectId, ParentRef parent,
                     Map<String, Overrides> agentOverrides, ActorRef<StartAck> replyTo) {
            this(workflowId, version, input, subjectId, parent, agentOverrides, replyTo, null, null);
        }
    }

    record StartAck(boolean accepted, int version, String message) implements JsonSerializable {}

    record AgentStepFinished(String stepKey, int attempt, TurnResult result) implements WorkflowCommand {}

    /** A person's decision on a human task node, or on a tool step whose outcome is unknown. */
    record CompleteTask(String stepKey, Decision decision, ActorRef<Ack> replyTo) implements WorkflowCommand {}

    record ExternalTaskFinished(String stepKey, JsonNode result, String error, ActorRef<Ack> replyTo)
            implements WorkflowCommand {}

    record EventArrived(String stepKey, int attempt, JsonNode payload) implements WorkflowCommand {}

    record SubflowFinished(String stepKey, int attempt, WorkflowResult result) implements WorkflowCommand {}

    record GetStatus(ActorRef<WorkflowStatus> replyTo) implements WorkflowCommand {}

    record GetResult(ActorRef<ResultReply> replyTo) implements WorkflowCommand {}

    /** The spec this instance runs, published or inline (a plan); null spec if not started. */
    record GetSpec(ActorRef<SpecJson> replyTo) implements WorkflowCommand {}

    record SpecJson(JsonNode spec) implements JsonSerializable {}

    record Cancel(String by, String reason, ActorRef<Ack> replyTo) implements WorkflowCommand {}

    /** Stops a running or waiting step and starts it again now, as a new attempt. */
    record RetryStep(String stepKey, String by, String reason, ActorRef<Ack> replyTo) implements WorkflowCommand {}

    /** Stops a running or waiting step and finishes it with {@code output}, as if it had produced it. */
    record SkipStep(String stepKey, JsonNode output, String by, String reason, ActorRef<Ack> replyTo)
            implements WorkflowCommand {}

    /** Throws inside the entity, for tests and demos of recovery. Ignored unless enabled in config. */
    record SimulateCrash() implements WorkflowCommand {}

    /** The task node's assignee declines; the task goes to the next candidate. */
    record DeclineTask(String stepKey, String by, String reason, ActorRef<Ack> replyTo) implements WorkflowCommand {}

    record Ack(boolean accepted, String message) implements JsonSerializable {}

    record ResultReply(WorkflowStatus status, JsonNode result, JsonNode state) implements JsonSerializable {}

    // ---- sent by the entity to itself; never leave the node ----

    record Loaded(GraphSpec spec, Map<String, JsonNode> payloads, java.util.Set<String> requested, Throwable error)
            implements WorkflowCommand {}

    record StartSpecLoaded(Start start, GraphSpec spec, Throwable error) implements WorkflowCommand {}

    record Stored(List<PayloadStore.Payload> payloads, List<WorkflowEvent> events, Consumer<WorkflowState> after,
                  Throwable error, int attempt) implements WorkflowCommand {}

    record StoreAgain(List<PayloadStore.Payload> payloads, List<WorkflowEvent> events, Consumer<WorkflowState> after,
                      int attempt) implements WorkflowCommand {}

    record ToolReplied(String stepKey, int attempt, JsonNode result, Throwable error) implements WorkflowCommand {}

    record DispatchFailed(String stepKey, int attempt, Throwable error) implements WorkflowCommand {}

    /** An event step's correlation expression gave no key to wait for. */
    record CorrelationFailed(String stepKey, int attempt, String message) implements WorkflowCommand {}

    record TimerFired(String stepKey, int attempt) implements WorkflowCommand {}

    record StepTimedOut(String stepKey, int attempt) implements WorkflowCommand {}

    record RetryTick() implements WorkflowCommand {}

    /** A robot finished, failed or faulted on a task node's task. */
    record RobotTaskFinished(String stepKey, int attempt, String robotId, JsonNode result, String error, boolean fault,
                             JsonNode milestones) implements WorkflowCommand {
        public RobotTaskFinished {
            result = Json.orNull(result);
            milestones = Json.orNull(milestones);
        }
    }

    /** What the failed plan finished, read from its child instance, for re-planning. */
    record ReplanReady(String stepKey, int attempt, int planVersion, String failure, JsonNode feedback)
            implements WorkflowCommand {}

    /** The assigner's choice for a task node step. */
    record AssignmentChosen(String stepKey, int attempt, String participant, String reason, Throwable error)
            implements WorkflowCommand {}

    record Idle() implements WorkflowCommand {}
}
