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
import io.durableagents.inbox.InboxIndexEntity;
import io.durableagents.inbox.TaskEntity;
import io.durableagents.inbox.TaskInboxEntity;
import io.durableagents.participant.AssignmentPolicy;
import io.durableagents.participant.ParticipantId;
import io.durableagents.participant.PersonDirectory;
import io.durableagents.participant.internal.Assigner;
import io.durableagents.participant.internal.PresenceStore;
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
    public final PresenceStore presence;
    public final Duration robotQueueLimit;
    public final PersonDirectory people;
    public final Assigner assigner;
    public final io.durableagents.trigger.internal.Triggers triggers;
    public final io.durableagents.skill.SkillRegistry skills;
    /** This node's copy of the live policy. */
    public final io.durableagents.governance.internal.PolicyCache policy;
    /** Skill settings set while running, such as from the console's policy; read at every turn. */
    public volatile io.durableagents.skill.SkillSettingsSource skillSettings = io.durableagents.skill.SkillSettingsSource.NONE;

    private final ClusterSharding sharding;
    private final java.util.Set<String> registeredInboxes = ConcurrentHashMap.newKeySet();
    private final Map<String, GraphSpec> specCache = new ConcurrentHashMap<>();

    public Services(ActorSystem<?> system, AgentRegistry agents, ToolRegistry tools, ModelGateway models,
                    PriceTable prices, PayloadStore payloads, ApprovalPolicy approvals, ExpressionEngine expressions,
                    DurableAgentsListener listener, ActivityFeed activity, Telemetry telemetry, AgentControlCache control,
                    Clock clock, Map<String, ExternalTaskHandler> externalHandlers, Duration sessionIdleTimeout,
                    Duration askTimeout, boolean allowSimulatedCrash, PersonDirectory people,
                    AssignmentPolicy assignmentPolicy, io.durableagents.trigger.internal.Triggers triggers,
                    io.durableagents.skill.SkillRegistry skills, io.durableagents.governance.internal.PolicyCache policy) {
        this.system = system;
        this.agents = agents;
        this.tools = tools;
        this.models = models;
        this.prices = prices;
        this.payloads = payloads;
        this.policy = policy;
        this.approvals = new io.durableagents.governance.internal.PolicyApprovals(approvals, policy);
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
        this.presence = new PresenceStore(system);
        this.robotQueueLimit = system.settings().config().getDuration("durable-agents.robot-offline-queue-limit");
        this.people = people;
        this.assigner = new Assigner(sharding, presence, expressions,
                new io.durableagents.governance.internal.PolicyAssignment(assignmentPolicy, policy), askTimeout);
        this.assigner.paused = id -> id.kind() == io.durableagents.participant.ParticipantId.Kind.ROBOT
                && policy.current().robotPaused(id.id());
        this.triggers = triggers;
        this.skills = skills;
        triggers.bind(this);
    }

    /**
     * The settings of every skill of an agent for one turn: each skill's resolved values with this runtime's overrides
     * applied, flat (later skills win on a name clash), and also under {@code skills.<id>}.
     */
    public com.fasterxml.jackson.databind.node.ObjectNode skillSettings(io.durableagents.agent.AgentDefinition def) {
        return skillSettings(def, policy.current());
    }

    /** The same under policy {@code p}, which need not be the one in force; for previews. */
    public com.fasterxml.jackson.databind.node.ObjectNode skillSettings(io.durableagents.agent.AgentDefinition def,
                                                                       io.durableagents.governance.Policy p) {
        com.fasterxml.jackson.databind.node.ObjectNode flat = Json.object();
        com.fasterxml.jackson.databind.node.ObjectNode bySkill = Json.object();
        for (io.durableagents.skill.ResolvedSkill rs : def.resolvedSkills()) {
            com.fasterxml.jackson.databind.node.ObjectNode one = rs.settings() == null ? Json.object()
                    : ((com.fasterxml.jackson.databind.node.ObjectNode) rs.settings()).deepCopy();
            com.fasterxml.jackson.databind.JsonNode fromPolicy = p.skillSettingsOf(def.type(), rs.id());
            if (fromPolicy != null) one.setAll((com.fasterxml.jackson.databind.node.ObjectNode) fromPolicy);
            com.fasterxml.jackson.databind.JsonNode over = skillSettings.settingsFor(def.type(), rs.id());
            if (over != null && over.isObject()) one.setAll((com.fasterxml.jackson.databind.node.ObjectNode) over);
            flat.setAll(one);
            bySkill.set(rs.id(), one);
        }
        flat.set("skills", bySkill);
        return flat;
    }

    /** The budget for this agent: the policy's, if it sets one, else the declared one. */
    public io.durableagents.agent.Budget budgetFor(io.durableagents.agent.AgentDefinition def) {
        io.durableagents.agent.Budget b = policy.current().budgetOf(def.type());
        return b != null ? b : def.budget();
    }

    /** The rule for one agent calling another: the policy's rules and switches, not autonomy. */
    public io.durableagents.approval.ApprovalRule agentCallRule(String agentType, String tool,
                                                               io.durableagents.approval.ApprovalRule declared) {
        return ((io.durableagents.governance.internal.PolicyApprovals) approvals).ruleForAgentCall(agentType, tool, declared);
    }

    public boolean toolOff(String agentType, String tool) {
        return policy.current().switchOf(agentType, tool) == io.durableagents.governance.ToolSwitch.OFF;
    }

    public boolean modelBlocked(String model) {
        return policy.current().blocks(model);
    }

    public ClusterSharding sharding() {
        return sharding;
    }

    // ---- human tasks ----

    public void openTask(HumanTask task) {
        sharding.entityRefFor(TaskEntity.TYPE_KEY, task.taskId()).tell(new TaskEntity.Open(task));
        activity.publish("inbox", task.taskId(), "TaskOpened", Json.object().put("role", task.role())
                .put("from", task.source() == null ? null : task.source().startsWith("workflow:")
                        ? "workflow:" + task.source().substring(9).replaceFirst("/.*$", "")
                        : task.source().startsWith("agent:") ? task.source().replaceFirst("/.*$", "") : null)
                .put("to", task.assignee() != null ? task.assignee().toString() : "role:" + task.role())
                .put("assignee", task.assignee() == null ? null : task.assignee().toString())
                .put("kind", task.kind().name()).put("title", task.title()).put("source", task.source()));
        try {
            listener.onTaskOpened(task);
        } catch (RuntimeException e) {
            system.log().warn("DurableAgentsListener.onTaskOpened failed: {}", e.toString());
        }
    }

    public void closeTask(String taskId, String by) {
        sharding.entityRefFor(TaskEntity.TYPE_KEY, taskId).tell(new TaskEntity.Close(by));
        activity.publish("inbox", taskId, "TaskClosed", Json.object().put("by", by));
    }

    /** The task entity is durable, so an open task survives a crash; nothing to do. */
    public void reopenTask(String taskId) {}

    /** Moves an open task to another role's inbox. */
    public void escalateTask(String taskId, String role, Instant deadline) {
        sharding.entityRefFor(TaskEntity.TYPE_KEY, taskId).tell(new TaskEntity.Reassign(role, null, deadline));
        activity.publish("inbox", taskId, "TaskEscalated", Json.object().put("role", role));
    }

    /** Offers an open task to another participant. */
    public void reassignTask(String taskId, String role, ParticipantId assignee, Instant deadline, String reason) {
        sharding.entityRefFor(TaskEntity.TYPE_KEY, taskId).tell(new TaskEntity.Reassign(role, assignee, deadline));
        activity.publish("inbox", taskId, "TaskAssigned", Json.object().put("assignee", assignee.toString())
                .put("reason", reason));
    }

    /** Called by {@link TaskEntity}: puts the task in an inbox and makes sure the inbox is listed. */
    public void placeTask(String inboxId, HumanTask task) {
        if (registeredInboxes.add(inboxId)) {
            sharding.entityRefFor(InboxIndexEntity.TYPE_KEY, InboxIndexEntity.ENTITY_ID).tell(new InboxIndexEntity.Register(inboxId));
        }
        sharding.entityRefFor(TaskInboxEntity.TYPE_KEY, inboxId).tell(new TaskInboxEntity.Add(task));
    }

    public void unplaceTask(String inboxId, String taskId) {
        sharding.entityRefFor(TaskInboxEntity.TYPE_KEY, inboxId).tell(new TaskInboxEntity.Remove(taskId));
    }

    // ---- robots ----

    /** A robot type with the connector that reaches its robots. */
    public record Fleet(io.durableagents.robot.RobotType<?, ?> type, io.durableagents.robot.FleetConnector<?> connector) {}

    private final Map<String, Fleet> fleets = new ConcurrentHashMap<>();

    public void addRobot(String robotId, Fleet fleet) {
        fleets.put(robotId, fleet);
    }

    public Fleet fleet(String robotId) {
        return fleets.get(robotId);
    }

    public java.util.Set<String> robotIds() {
        return new java.util.TreeSet<>(fleets.keySet());
    }

    /** Sends a task node's task to a robot entity. */
    public void assignRobotTask(String robotId, String taskId, String instanceId, String stepKey, int attempt,
                                String capability, JsonNode input) {
        sharding.entityRefFor(io.durableagents.robot.internal.RobotEntity.TYPE_KEY, robotId)
                .tell(new io.durableagents.robot.internal.RobotEntity.AssignTask(taskId, instanceId, stepKey, attempt,
                        capability, input));
    }

    public void cancelRobotTask(String robotId, String taskId) {
        sharding.entityRefFor(io.durableagents.robot.internal.RobotEntity.TYPE_KEY, robotId)
                .tell(new io.durableagents.robot.internal.RobotEntity.CancelTask(taskId));
    }

    // ---- agents ----

    public void startTurn(String agentType, String sessionId, String turnId, JsonNode input, String subjectId,
                          ReplyTarget replyTo, Overrides overrides) {
        startTurn(agentType, sessionId, turnId, input, subjectId, replyTo, overrides, null);
    }

    public void startTurn(String agentType, String sessionId, String turnId, JsonNode input, String subjectId,
                          ReplyTarget replyTo, Overrides overrides, io.durableagents.agent.CallContext callContext) {
        sharding.entityRefFor(AgentSessionEntity.TYPE_KEY, AgentSessionEntity.entityId(agentType, sessionId))
                .tell(new SessionCommand.StartTurn(turnId, input, subjectId, replyTo, overrides, callContext));
    }

    /** Sends a called agent's answer to the session that called it. */
    public void deliverToSession(ReplyTarget.ToSession target, io.durableagents.agent.TurnResult result) {
        sharding.entityRefFor(AgentSessionEntity.TYPE_KEY, AgentSessionEntity.entityId(target.agentType(), target.sessionId()))
                .tell(new SessionCommand.AgentCallFinished(target.turnId(), target.toolCallId(), target.callId(), result));
    }

    /** Cancels a running turn; does nothing if the turn has ended. */
    public void cancelTurn(String agentType, String sessionId, String turnId, String by, String reason) {
        sharding.entityRefFor(AgentSessionEntity.TYPE_KEY, AgentSessionEntity.entityId(agentType, sessionId))
                .tell(new SessionCommand.CancelTurn(turnId, by, reason));
    }

    public void registerWaitingSession(String agentType, String sessionEntityId) {
        sharding.entityRefFor(AgentControlEntity.TYPE_KEY, agentType)
                .tell(new AgentControlEntity.RegisterWaiting(sessionEntityId));
    }

    private String budgetEntityId(String agentType) {
        return agentType + "|" + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /** Reserves a call's input and up to {@code wantOut} reply tokens from the agent type's daily budget. */
    public CompletionStage<BudgetEntity.Reservation> reserveDailyBudget(String agentType, String callId, long inTokens,
                                                                         BigDecimal inSpend, long wantOut, long minOut,
                                                                         BigDecimal outPerToken, Budget budget) {
        return sharding.entityRefFor(BudgetEntity.TYPE_KEY, budgetEntityId(agentType))
                .ask(r -> new BudgetEntity.Reserve(callId, inTokens, inSpend, wantOut, minOut, outPerToken,
                        budget.maxTokensPerDay(), budget.maxSpendPerDay(), r), askTimeout);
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

    /** Starts a plan node's plan as a child instance running the given spec. */
    public void startPlan(String childInstanceId, JsonNode spec, JsonNode input, String subjectId,
                          WorkflowCommand.ParentRef parent, Map<String, Overrides> overrides) {
        sharding.entityRefFor(WorkflowEntity.TYPE_KEY, childInstanceId)
                .tell(new WorkflowCommand.Start(spec.path("id").asText(), null, input, subjectId, parent, overrides, null,
                        "plan:" + parent.instanceId() + "/" + parent.stepKey(), spec));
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
