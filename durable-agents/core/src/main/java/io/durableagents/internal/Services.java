package io.durableagents.internal;

import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.DurableAgentsListener;
import io.durableagents.ControlEvent;
import io.durableagents.activity.ActivityFeed;
import io.durableagents.agent.AgentRegistry;
import io.durableagents.agent.Budget;
import io.durableagents.agent.Overrides;
import io.durableagents.agent.ReplyTarget;
import io.durableagents.agent.TurnResult;
import io.durableagents.agent.internal.AgentControlCache;
import io.durableagents.agent.internal.AgentControlEntity;
import io.durableagents.agent.internal.AgentSessionEntity;
import io.durableagents.agent.internal.BudgetEntity;
import io.durableagents.agent.internal.SessionCommand;
import io.durableagents.approval.ApprovalPolicy;
import io.durableagents.expr.ExpressionEngine;
import io.durableagents.inbox.HumanTask;
import io.durableagents.inbox.TaskInboxEntity;
import io.durableagents.json.Json;
import io.durableagents.model.ModelGateway;
import io.durableagents.model.PriceTable;
import io.durableagents.payload.PayloadStore;
import io.durableagents.telemetry.Telemetry;
import io.durableagents.tool.ToolRegistry;
import io.durableagents.workflow.ExternalTaskHandler;
import io.durableagents.workflow.GraphSpec;
import io.durableagents.workflow.GraphSpecs;
import io.durableagents.workflow.WorkflowResult;
import io.durableagents.workflow.internal.EventWaitEntity;
import io.durableagents.workflow.internal.SpecEntity;
import io.durableagents.workflow.internal.WorkflowCommand;
import io.durableagents.workflow.internal.WorkflowEntity;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Everything an entity needs from the rest of the library on its node. Not part of the public API.
 */
public final class Services {

    public final ActorSystem<?> system;
    public final AgentRegistry agents;
    public final ToolRegistry tools;
    public final ModelGateway models;
    public final PriceTable prices;
    public final PayloadStore payloads;
    public final ApprovalPolicy approvals;
    public final ExpressionEngine expressions;
    public final DurableAgentsListener listener;
    public final ActivityFeed activity;
    public final Telemetry telemetry;
    public final AgentControlCache control;
    public final Clock clock;
    public final Map<String, ExternalTaskHandler> externalHandlers;
    public final Duration sessionIdleTimeout;
    public final Duration askTimeout;
    public final boolean allowSimulatedCrash;

    private final ClusterSharding sharding;
    private final Map<String, GraphSpec> specCache = new ConcurrentHashMap<>();

    public Services(ActorSystem<?> system, AgentRegistry agents, ToolRegistry tools, ModelGateway models,
                    PriceTable prices, PayloadStore payloads, ApprovalPolicy approvals, ExpressionEngine expressions,
                    DurableAgentsListener listener, ActivityFeed activity, Telemetry telemetry, AgentControlCache control,
                    Clock clock, Map<String, ExternalTaskHandler> externalHandlers, Duration sessionIdleTimeout,
                    Duration askTimeout, boolean allowSimulatedCrash) {
        this.system = system;
        this.agents = agents;
        this.tools = tools;
        this.models = models;
        this.prices = prices;
        this.payloads = payloads;
        this.approvals = approvals;
        this.expressions = expressions;
        this.listener = listener;
        this.activity = activity;
        this.telemetry = telemetry;
        this.control = control;
        this.clock = clock;
        this.externalHandlers = Map.copyOf(externalHandlers);
        this.sessionIdleTimeout = sessionIdleTimeout;
        this.askTimeout = askTimeout;
        this.allowSimulatedCrash = allowSimulatedCrash;
        this.sharding = ClusterSharding.get(system);
    }

    public ClusterSharding sharding() {
        return sharding;
    }

    // ---- human tasks ----

    public void openTask(HumanTask task) {
        sharding.entityRefFor(TaskInboxEntity.TYPE_KEY, TaskInboxEntity.ENTITY_ID).tell(new TaskInboxEntity.Open(task));
        activity.publish("inbox", task.taskId(), "TaskOpened", Json.object().put("role", task.role())
                .put("kind", task.kind().name()).put("title", task.title()).put("source", task.source()));
        try {
            listener.onTaskOpened(task);
        } catch (RuntimeException e) {
            system.log().warn("DurableAgentsListener.onTaskOpened failed: {}", e.toString());
        }
    }

    public void closeTask(String taskId, String by) {
        sharding.entityRefFor(TaskInboxEntity.TYPE_KEY, TaskInboxEntity.ENTITY_ID).tell(new TaskInboxEntity.Close(taskId, by));
        activity.publish("inbox", taskId, "TaskClosed", Json.object().put("by", by));
    }

    /** The inbox is durable, so an open task survives a crash; nothing to do. */
    public void reopenTask(String taskId) {}

    public void escalateTask(String taskId, String role, Instant deadline) {
        sharding.entityRefFor(TaskInboxEntity.TYPE_KEY, TaskInboxEntity.ENTITY_ID)
                .tell(new TaskInboxEntity.Reassign(taskId, role, deadline));
        activity.publish("inbox", taskId, "TaskEscalated", Json.object().put("role", role));
    }

    // ---- agents ----

    public void startTurn(String agentType, String sessionId, String turnId, JsonNode input, String subjectId,
                          ReplyTarget replyTo, Overrides overrides) {
        sharding.entityRefFor(AgentSessionEntity.TYPE_KEY, AgentSessionEntity.entityId(agentType, sessionId))
                .tell(new SessionCommand.StartTurn(turnId, input, subjectId, replyTo, overrides));
    }

    public void registerWaitingSession(String agentType, String sessionEntityId) {
        sharding.entityRefFor(AgentControlEntity.TYPE_KEY, agentType)
                .tell(new AgentControlEntity.RegisterWaiting(sessionEntityId));
    }

    private String budgetEntityId(String agentType) {
        return agentType + "|" + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    public CompletionStage<BudgetEntity.Reservation> reserveDailyBudget(String agentType, String callId, long tokens,
                                                                         BigDecimal spend, Budget budget) {
        return sharding.entityRefFor(BudgetEntity.TYPE_KEY, budgetEntityId(agentType))
                .ask(r -> new BudgetEntity.Reserve(callId, tokens, spend, budget.maxTokensPerDay(), budget.maxSpendPerDay(), r),
                        askTimeout);
    }

    public void settleDailyBudget(String agentType, String callId, long tokens, BigDecimal spend, Budget budget) {
        if (!budget.hasDailyLimit()) return;
        sharding.entityRefFor(BudgetEntity.TYPE_KEY, budgetEntityId(agentType))
                .tell(new BudgetEntity.Settle(callId, tokens, spend));
    }

    public void controlEvent(String source, String kind, String message) {
        activity.publish("control", source, kind, Json.object().put("message", message));
        try {
            listener.onControlEvent(new ControlEvent(source, kind, message, clock.instant()));
        } catch (RuntimeException e) {
            system.log().warn("DurableAgentsListener.onControlEvent failed: {}", e.toString());
        }
    }

    // ---- workflows ----

    public void deliverToWorkflow(String instanceId, String stepKey, int attempt, TurnResult result) {
        sharding.entityRefFor(WorkflowEntity.TYPE_KEY, instanceId)
                .tell(new WorkflowCommand.AgentStepFinished(stepKey, attempt, result));
    }

    public void subscribeEvent(String eventType, String key, String instanceId, String stepKey, int attempt) {
        sharding.entityRefFor(EventWaitEntity.TYPE_KEY, eventType + "|" + key)
                .tell(new EventWaitEntity.Subscribe(new EventWaitEntity.Waiter(instanceId, stepKey, attempt)));
    }

    public void startSubflow(String childInstanceId, String workflowId, JsonNode input, String subjectId,
                             WorkflowCommand.ParentRef parent, Map<String, Overrides> overrides) {
        sharding.entityRefFor(WorkflowEntity.TYPE_KEY, childInstanceId)
                .tell(new WorkflowCommand.Start(workflowId, null, input, subjectId, parent, overrides, null));
    }

    public void notifyParent(WorkflowCommand.ParentRef parent, WorkflowResult result) {
        sharding.entityRefFor(WorkflowEntity.TYPE_KEY, parent.instanceId())
                .tell(new WorkflowCommand.SubflowFinished(parent.stepKey(), parent.attempt(), result));
    }

    /** A published spec version; null version means the newest. Published versions never change, so they are cached. */
    public CompletionStage<GraphSpec> spec(String workflowId, Integer version) {
        if (version != null) {
            GraphSpec cached = specCache.get(workflowId + "@" + version);
            if (cached != null) return CompletableFuture.completedFuture(cached);
        }
        return sharding.entityRefFor(SpecEntity.TYPE_KEY, workflowId)
                .<SpecEntity.SpecReply>ask(r -> new SpecEntity.Get(version, r), askTimeout)
                .thenApply(reply -> {
                    if (reply.spec() == null) {
                        throw new IllegalArgumentException("Workflow " + workflowId
                                + (version == null ? " is not published" : " has no version " + version));
                    }
                    GraphSpec spec = GraphSpecs.parse(reply.spec()).withVersion(reply.version());
                    specCache.put(workflowId + "@" + reply.version(), spec);
                    return spec;
                });
    }
}
