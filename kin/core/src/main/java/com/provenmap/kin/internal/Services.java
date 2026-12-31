package com.provenmap.kin.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.KinListener;
import com.provenmap.kin.ControlEvent;
import com.provenmap.kin.activity.ActivityFeed;
import com.provenmap.kin.agent.AgentRegistry;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.agent.Overrides;
import com.provenmap.kin.agent.ReplyTarget;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.agent.internal.AgentControlCache;
import com.provenmap.kin.agent.internal.AgentControlEntity;
import com.provenmap.kin.agent.internal.AgentSessionEntity;
import com.provenmap.kin.agent.internal.BudgetEntity;
import com.provenmap.kin.agent.internal.SessionCommand;
import com.provenmap.kin.approval.ApprovalPolicy;
import com.provenmap.kin.expr.ExpressionEngine;
import com.provenmap.kin.inbox.HumanTask;
import com.provenmap.kin.inbox.InboxIndexEntity;
import com.provenmap.kin.inbox.TaskEntity;
import com.provenmap.kin.inbox.TaskInboxEntity;
import com.provenmap.kin.participant.AssignmentPolicy;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.participant.PersonDirectory;
import com.provenmap.kin.participant.internal.Assigner;
import com.provenmap.kin.participant.internal.PresenceStore;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ModelGateway;
import com.provenmap.kin.model.PriceTable;
import com.provenmap.kin.payload.PayloadStore;
import com.provenmap.kin.telemetry.Telemetry;
import com.provenmap.kin.tool.ToolRegistry;
import com.provenmap.kin.workflow.ExternalTaskHandler;
import com.provenmap.kin.workflow.GraphSpec;
import com.provenmap.kin.workflow.GraphSpecs;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.internal.EventWaitEntity;
import com.provenmap.kin.workflow.internal.SpecEntity;
import com.provenmap.kin.workflow.internal.WorkflowCommand;
import com.provenmap.kin.workflow.internal.WorkflowEntity;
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
    public final KinListener listener;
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
    /** How long an online robot may send nothing before it counts as offline; zero turns the check off. */
    public final Duration robotSilenceLimit;
    public final Duration robotSendRetry;
    /** How often a task node with waitForFree asks again for a participant. */
    public final Duration taskWaitInterval;
    public final PersonDirectory people;
    public final Assigner assigner;
    public final com.provenmap.kin.trigger.internal.Triggers triggers;
    public final com.provenmap.kin.skill.SkillRegistry skills;
    /** What extensions change while running, such as the governance module's live policy. */
    public final com.provenmap.kin.extension.RuntimeOverrides overrides;
    /** Skill settings set while running, such as from the console's policy; read at every turn. */
    public volatile com.provenmap.kin.skill.SkillSettingsSource skillSettings = com.provenmap.kin.skill.SkillSettingsSource.NONE;

    private final ClusterSharding sharding;
    private volatile String notRunning = "The runtime is not started. Call start() on it first";
    private final java.util.Set<String> registeredInboxes = ConcurrentHashMap.newKeySet();
    private final Map<String, GraphSpec> specCache = new ConcurrentHashMap<>();

    public Services(ActorSystem<?> system, AgentRegistry agents, ToolRegistry tools, ModelGateway models,
                    PriceTable prices, PayloadStore payloads, ApprovalPolicy approvals, ExpressionEngine expressions,
                    KinListener listener, ActivityFeed activity, Telemetry telemetry, AgentControlCache control,
                    Clock clock, Map<String, ExternalTaskHandler> externalHandlers, Duration sessionIdleTimeout,
                    Duration askTimeout, boolean allowSimulatedCrash, PersonDirectory people,
                    AssignmentPolicy assignmentPolicy, com.provenmap.kin.trigger.internal.Triggers triggers,
                    com.provenmap.kin.skill.SkillRegistry skills, com.provenmap.kin.extension.RuntimeOverrides overrides) {
        this.system = system;
        this.agents = agents;
        this.tools = tools;
        this.models = models;
        this.prices = prices;
        this.payloads = payloads;
        this.overrides = overrides;
        this.approvals = overrides.approvals(approvals);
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
        this.robotQueueLimit = system.settings().config().getDuration("kin.robot-offline-queue-limit");
        this.robotSilenceLimit = system.settings().config().getDuration("kin.robot-silence-limit");
        this.robotSendRetry = system.settings().config().getDuration("kin.robot-send-retry-interval");
        this.taskWaitInterval = system.settings().config().getDuration("kin.task-wait-interval");
        this.people = people;
        this.assigner = new Assigner(sharding, presence, expressions, overrides.assignment(assignmentPolicy), askTimeout);
        this.assigner.paused = id -> id.kind() == com.provenmap.kin.participant.ParticipantId.Kind.ROBOT
                && overrides.robotPaused(id.id());
        this.triggers = triggers;
        this.skills = skills;
        triggers.bind(this);
    }

    /**
     * The settings of every skill of an agent for one turn: each skill's resolved values with this runtime's overrides
     * applied, flat (later skills win on a name clash), and also under {@code skills.<id>}.
     */
    public com.fasterxml.jackson.databind.node.ObjectNode skillSettings(com.provenmap.kin.agent.AgentDefinition def) {
        return skillSettings(def, overrides);
    }

    /** The same under other overrides, which need not be the ones in force; for previews. */
    public com.fasterxml.jackson.databind.node.ObjectNode skillSettings(com.provenmap.kin.agent.AgentDefinition def,
                                                                       com.provenmap.kin.extension.RuntimeOverrides p) {
        com.fasterxml.jackson.databind.node.ObjectNode flat = Json.object();
        com.fasterxml.jackson.databind.node.ObjectNode bySkill = Json.object();
        for (com.provenmap.kin.skill.ResolvedSkill rs : def.resolvedSkills()) {
            com.fasterxml.jackson.databind.node.ObjectNode one = rs.settings() == null ? Json.object()
                    : ((com.fasterxml.jackson.databind.node.ObjectNode) rs.settings()).deepCopy();
            com.fasterxml.jackson.databind.JsonNode fromPolicy = p.skillSettings(def.type(), rs.id());
            if (fromPolicy != null && fromPolicy.isObject()) one.setAll((com.fasterxml.jackson.databind.node.ObjectNode) fromPolicy);
            com.fasterxml.jackson.databind.JsonNode over = skillSettings.settingsFor(def.type(), rs.id());
            if (over != null && over.isObject()) one.setAll((com.fasterxml.jackson.databind.node.ObjectNode) over);
            flat.setAll(one);
            bySkill.set(rs.id(), one);
        }
        flat.set("skills", bySkill);
        return flat;
    }

    /** The budget for this agent: an extension's, if it sets one, else the declared one. */
    public com.provenmap.kin.agent.Budget budgetFor(com.provenmap.kin.agent.AgentDefinition def) {
        com.provenmap.kin.agent.Budget b = overrides.budget(def.type());
        return b != null ? b : def.budget();
    }

    /** The rule for one agent calling another: an extension's rules and switches, not autonomy. */
    public com.provenmap.kin.approval.ApprovalRule agentCallRule(String agentType, String tool,
                                                               com.provenmap.kin.approval.ApprovalRule declared) {
        return overrides.agentCallRule(agentType, tool, declared);
    }

    public boolean toolOff(String agentType, String tool) {
        return overrides.toolOff(agentType, tool);
    }

    public boolean modelBlocked(String model) {
        return overrides.modelBlocked(model);
    }

    private final java.util.concurrent.atomic.AtomicInteger runningToolCalls = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean draining;

    /** A tool call was made; {@link #toolCallEnded} follows when its result or failure is in. */
    public void toolCallBegan() {
        runningToolCalls.incrementAndGet();
    }

    public void toolCallEnded() {
        runningToolCalls.decrementAndGet();
    }

    public int runningToolCalls() {
        return runningToolCalls.get();
    }

    /** True once the runtime is stopping: sessions start no new tool call, and running ones may finish. */
    public boolean draining() {
        return draining;
    }

    public void drain() {
        draining = true;
    }

    /** For calls from outside the entities. Fails until the runtime is started, and after it has stopped. */
    public ClusterSharding sharding() {
        String why = notRunning;
        if (why != null) throw new IllegalStateException(why);
        return sharding;
    }

    public void requireRunning() {
        String why = notRunning;
        if (why != null) throw new IllegalStateException(why);
    }

    /** Called by the runtime just before the entity types are started. */
    public void started() {
        notRunning = null;
    }

    public void stopped(String reason) {
        notRunning = "The runtime has stopped: " + reason;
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
            system.log().warn("KinListener.onTaskOpened failed: {}", e.toString());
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
    public record Fleet(com.provenmap.kin.robot.RobotType<?, ?> type, com.provenmap.kin.robot.FleetConnector<?> connector) {}

    private final Map<String, Fleet> fleets = new ConcurrentHashMap<>();

    public void addRobot(String robotId, Fleet fleet) {
        fleets.put(robotId, fleet);
    }

    public Fleet fleet(String robotId) {
        return fleets.get(robotId);
    }

    private final Map<String, Fleet> fleetsByType = new ConcurrentHashMap<>();

    public void addFleet(Fleet fleet) {
        fleetsByType.put(fleet.type().name(), fleet);
    }

    public Fleet fleetOfType(String type) {
        return type == null ? null : fleetsByType.get(type);
    }

    /** The fleet of a robot its connector listed at startup, or of one enrolled at run time with this type. */
    public Fleet fleetFor(String robotId, String type) {
        Fleet f = fleets.get(robotId);
        return f != null ? f : fleetOfType(type);
    }

    public java.util.Set<String> robotIds() {
        return new java.util.TreeSet<>(fleets.keySet());
    }

    /** Sends a task node's task to a robot entity. */
    public void assignRobotTask(String robotId, String taskId, String instanceId, String stepKey, int attempt,
                                String capability, JsonNode input) {
        sharding.entityRefFor(com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY, robotId)
                .tell(new com.provenmap.kin.robot.internal.RobotEntity.AssignTask(taskId, instanceId, stepKey, attempt,
                        capability, input));
    }

    public void cancelRobotTask(String robotId, String taskId) {
        sharding.entityRefFor(com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY, robotId)
                .tell(new com.provenmap.kin.robot.internal.RobotEntity.CancelTask(taskId));
    }

    // ---- agents ----

    public void startTurn(String agentType, String sessionId, String turnId, JsonNode input, String subjectId,
                          ReplyTarget replyTo, Overrides overrides) {
        startTurn(agentType, sessionId, turnId, input, subjectId, replyTo, overrides, null);
    }

    public void startTurn(String agentType, String sessionId, String turnId, JsonNode input, String subjectId,
                          ReplyTarget replyTo, Overrides overrides, com.provenmap.kin.agent.CallContext callContext) {
        sharding.entityRefFor(AgentSessionEntity.TYPE_KEY, AgentSessionEntity.entityId(agentType, sessionId))
                .tell(new SessionCommand.StartTurn(turnId, input, subjectId, replyTo, overrides, callContext));
    }

    /** Sends a called agent's answer to the session that called it. */
    public void deliverToSession(ReplyTarget.ToSession target, com.provenmap.kin.agent.TurnResult result) {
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
            system.log().warn("KinListener.onControlEvent failed: {}", e.toString());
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
