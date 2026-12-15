package io.durableagents.workflow.internal;

import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.agent.Overrides;
import io.durableagents.agent.TurnResult;
import io.durableagents.approval.Decision;
import io.durableagents.internal.JsonSerializable;
import io.durableagents.payload.PayloadStore;
import io.durableagents.workflow.GraphSpec;
import io.durableagents.workflow.WorkflowResult;
import io.durableagents.workflow.WorkflowStatus;
import org.apache.pekko.actor.typed.ActorRef;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Messages a workflow instance accepts. The ones after the first block are sent only by the entity to itself. */
public sealed interface WorkflowCommand extends JsonSerializable {

    record ParentRef(String instanceId, String stepKey, int attempt) implements JsonSerializable {}

    /** Starts the instance. Starting an instance that already exists is accepted and changes nothing. */
    record Start(String workflowId, Integer version, JsonNode input, String subjectId, ParentRef parent,
                 Map<String, Overrides> agentOverrides, ActorRef<StartAck> replyTo) implements WorkflowCommand {}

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

    record Cancel(String by, String reason, ActorRef<Ack> replyTo) implements WorkflowCommand {}

    /** Throws inside the entity, for tests and demos of recovery. Ignored unless enabled in config. */
    record SimulateCrash() implements WorkflowCommand {}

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

    record TimerFired(String stepKey, int attempt) implements WorkflowCommand {}

    record StepTimedOut(String stepKey, int attempt) implements WorkflowCommand {}

    record RetryTick() implements WorkflowCommand {}

    record Idle() implements WorkflowCommand {}
}
