package com.provenmap.durableagents.agent.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.agent.AgentCall;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.CallContext;
import com.provenmap.durableagents.agent.AgentReply;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.agent.Guardrail;
import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.agent.PromptTemplate;
import com.provenmap.durableagents.agent.ReplyTarget;
import com.provenmap.durableagents.agent.ToolGrant;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.agent.internal.SessionCommand.*;
import com.provenmap.durableagents.agent.internal.SessionEvent.*;
import com.provenmap.durableagents.agent.internal.SessionState.*;
import com.provenmap.durableagents.approval.ApprovalMode;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.hook.AgentHook;
import com.provenmap.durableagents.hook.HookContext;
import com.provenmap.durableagents.hook.HookDecision;
import com.provenmap.durableagents.hook.HookPoint;
import com.provenmap.durableagents.skill.InstructionSection;
import com.provenmap.durableagents.skill.ResolvedSkill;
import com.provenmap.durableagents.skill.Skill;
import com.provenmap.durableagents.inbox.HumanTask;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.json.SchemaValidator;
import com.provenmap.durableagents.model.ChatMessage;
import com.provenmap.durableagents.model.ModelException;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.TokenListener;
import com.provenmap.durableagents.model.TokenUsage;
import com.provenmap.durableagents.model.ToolCallRequest;
import com.provenmap.durableagents.model.ToolSpec;
import com.provenmap.durableagents.payload.PayloadRef;
import com.provenmap.durableagents.payload.PayloadStore.Payload;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import io.opentelemetry.api.trace.Span;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.PostStop;
import org.apache.pekko.actor.typed.SupervisorStrategy;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.TimerScheduler;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityContext;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.cluster.sharding.typed.ShardingEnvelope;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.RecoveryCompleted;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.Effect;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;
import org.apache.pekko.persistence.typed.javadsl.SignalHandler;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * One agent session: an event-sourced entity, identified by agent type and session id, sharded across the cluster.
 *
 * <p>The entity never acts and then records. Every step follows the same pattern: decide the next action from the
 * state, write any payload text to the payload store, persist the event, and only then perform the action. After a
 * crash the same {@link #drive} method reads the recovered state and carries on:
 * <ul>
 *   <li>a model call that finished is read from the journal, never made again (rule 2);</li>
 *   <li>a model call that started and did not finish is made again; it changes nothing outside (rule 3);</li>
 *   <li>a tool call that started and did not finish is retried only if the tool is idempotent, with the same
 *       idempotency key; otherwise it goes to a person (rules 3 and 4).</li>
 * </ul>
 */
public final class AgentSessionEntity extends EventSourcedBehavior<SessionCommand, SessionEvent, SessionState> {

    public static final EntityTypeKey<SessionCommand> TYPE_KEY = EntityTypeKey.create(SessionCommand.class, "durable-agents-session");

    public static String entityId(String agentType, String sessionId) {
        return agentType + "|" + sessionId;
    }

    public static String taskId(String entityId, String toolCallId) {
        return com.provenmap.durableagents.inbox.TaskIds.session(entityId, toolCallId);
    }

    public static Behavior<SessionCommand> create(EntityContext<SessionCommand> ec, Services services) {
        return Behaviors.setup(ctx -> Behaviors.withTimers(timers ->
                new AgentSessionEntity(ctx, timers, ec.getShard(), ec.getEntityId(), services)));
    }

    private final ActorContext<SessionCommand> ctx;
    private final TimerScheduler<SessionCommand> timers;
    private final ActorRef<ClusterSharding.ShardCommand> shard;
    private final String entityId;
    private final String agentType;
    private final String sessionId;
    private final Services svc;

    // In-memory only: lost on crash and rebuilt from the journal and the payload store.
    private final Map<String, JsonNode> cache = new HashMap<>();
    private final Set<String> issued = new HashSet<>();
    private final Set<String> tasksReopened = new HashSet<>();
    private final Set<String> summaryTried = new HashSet<>();
    private boolean hydrated = false;
    private String busy = null;
    private boolean wakeSent = false;
    /** HookApplied events and payloads to write with the next step's events. */
    private final List<SessionEvent> pendingHookEvents = new ArrayList<>();
    private final List<Payload> pendingHookPayloads = new ArrayList<>();

    private AgentSessionEntity(ActorContext<SessionCommand> ctx, TimerScheduler<SessionCommand> timers,
                               ActorRef<ClusterSharding.ShardCommand> shard, String entityId, Services services) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + entityId),
                SupervisorStrategy.restartWithBackoff(Duration.ofMillis(200), Duration.ofSeconds(5), 0.2));
        this.ctx = ctx;
        this.timers = timers;
        this.shard = shard;
        this.entityId = entityId;
        int bar = entityId.indexOf('|');
        this.agentType = entityId.substring(0, bar);
        this.sessionId = entityId.substring(bar + 1);
        this.svc = services;
    }

    @Override
    public SessionState emptyState() {
        return SessionState.empty(agentType, sessionId);
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(100, 2);
    }

    @Override
    public EventHandler<SessionState, SessionEvent> eventHandler() {
        return newEventHandlerBuilder().forAnyState().onAnyEvent(SessionState::apply);
    }

    @Override
    public SignalHandler<SessionState> signalHandler() {
        return newSignalHandlerBuilder()
                .onSignal(RecoveryCompleted.instance(), this::onRecovered)
                .onSignal(PostStop.instance(), s -> svc.activity.publish("session", entityId, "EntityStopped", null))
                .build();
    }

    @Override
    public CommandHandler<SessionCommand, SessionEvent, SessionState> commandHandler() {
        return newCommandHandlerBuilder().forAnyState().onAnyCommand(this::onCommand);
    }

    // ------------------------------------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------------------------------------

    private Effect<SessionEvent, SessionState> onCommand(SessionState s, SessionCommand cmd) {
        return switch (cmd) {
            case StartTurn c -> (!hydrated || busy != null) ? Effect().stash() : onStartTurn(s, c);
            case Decide c -> (!hydrated || busy != null) ? Effect().stash() : onDecide(s, c);
            case PauseSession c -> (!hydrated || busy != null) ? Effect().stash()
                    : s.paused() ? Effect().none()
                    : persistNow(List.of(new SessionPaused(turnIdOf(s), c.by(), "operator", now())), ns -> {});
            case ResumeSession c -> (!hydrated || busy != null) ? Effect().stash()
                    : !s.paused() ? Effect().none()
                    : persistNow(List.of(new SessionResumed(turnIdOf(s), c.by(), now())), ns -> {});
            case Wake c -> {
                if (!hydrated || busy != null) yield Effect().stash();
                if (s.paused() && "agent-type".equals(s.pauseReason()) && !svc.control.isPaused(agentType)) {
                    yield persistNow(List.of(new SessionResumed(turnIdOf(s), "agent-type", now())), ns -> {});
                }
                yield Effect().none();
            }
            case GetView c -> {
                c.replyTo().tell(view(s));
                yield Effect().none();
            }
            case SimulateCrash c -> {
                if (svc.allowSimulatedCrash) throw new IllegalStateException("Simulated crash of session " + entityId);
                yield Effect().none();
            }
            case BudgetChecked c -> onBudgetChecked(s, c);
            case ModelReplied c -> busy != null ? Effect().stash() : onModelReplied(s, c);
            case SummaryReplied c -> onSummaryReplied(s, c);
            case ToolReplied c -> busy != null ? Effect().stash() : onToolReplied(s, c);
            case CancelTurn c -> (!hydrated || busy != null) ? Effect().stash() : onCancelTurn(s, c);
            case AgentCallFinished c -> (!hydrated || busy != null) ? Effect().stash() : onAgentCallFinished(s, c);
            case AgentCallTimedOut c -> (!hydrated || busy != null) ? Effect().stash() : onAgentCallTimedOut(s, c);
            case Stored c -> onStored(s, c);
            case StoreAgain c -> {
                pipeStore(c.payloads(), c.events(), c.after(), c.attempt());
                yield Effect().none();
            }
            case Hydrated c -> onHydrated(s, c);
            case Redeliver c -> {
                deliver(c.record(), c.output(), c.target());
                yield Effect().none();
            }
            case RetryTick c -> {
                drive(s);
                yield Effect().none();
            }
            case ApprovalTimeout c -> onApprovalTimeout(s, c);
            case HooksRan c -> {
                busy = null;
                HookChain o = c.error() != null ? HookChain.failed(c.error()) : (HookChain) c.outcome();
                c.then().accept(o);
                yield busy == null ? Effect().unstashAll() : Effect().none();
            }
            case Idle c -> {
                if (s.turn() == null && busy == null) shard.tell(new ClusterSharding.Passivate<>(ctx.getSelf()));
                yield Effect().none();
            }
        };
    }

    private Effect<SessionEvent, SessionState> onStartTurn(SessionState s, StartTurn c) {
        TurnRecord done = s.recentTurn(c.turnId());
        if (done != null && done.handedOffTo() != null) {
            // The turn handed its conversation over: the agent that took it answers, from its own record if done.
            String[] to = done.handedOffTo().split("\t", 3);
            svc.startTurn(to[0], to[1], to[2], c.input(), c.subjectId(), c.replyTo(), Overrides.NONE, c.callContext());
            return Effect().none();
        }
        if (done != null) {
            // Never re-run a finished turn: answer again from the record.
            ReplyTarget target = c.replyTo();
            if (done.outputRef() == null) {
                ctx.getSelf().tell(new Redeliver(done, null, target));
            } else {
                ctx.pipeToSelf(svc.payloads.get(done.outputRef()),
                        (o, err) -> new Redeliver(done, o == null ? null : o.orElse(null), target));
            }
            return Effect().none();
        }
        if (s.turn() != null) {
            if (s.turn().turnId().equals(c.turnId())) return Effect().none(); // already running
            TurnResult busyResult = new TurnResult(agentType, sessionId, c.turnId(), TurnResult.Status.FAILED, null,
                    "BUSY", "The session is running turn " + s.turn().turnId(), 0, 0, BigDecimal.ZERO, null, null);
            deliverResult(busyResult, c.replyTo());
            return Effect().none();
        }
        CallContext cc = c.callContext();
        if (cc != null && (cc.contains(entityId) || cc.depth() > cc.maxDepth())) {
            deliverResult(new TurnResult(agentType, sessionId, c.turnId(), TurnResult.Status.FAILED, null, "CALL_REFUSED",
                    cc.contains(entityId) ? "Session " + entityId + " is already in the chain of calls"
                            : "The chain of calls is longer than " + cc.maxDepth(), 0, 0, BigDecimal.ZERO, null, null),
                    c.replyTo());
            return Effect().none();
        }
        String rolledOut = svc.overrides.versionFor(agentType, sessionId);
        String version = c.overrides() != null && c.overrides().agentVersion() != null ? c.overrides().agentVersion()
                : rolledOut != null && svc.agents.get(agentType, rolledOut).isPresent()
                ? rolledOut : svc.control.activeVersion(agentType);
        AgentDefinition def = version == null ? svc.agents.latest(agentType).orElse(null)
                : svc.agents.get(agentType, version).orElse(null);
        if (def == null) {
            deliverResult(new TurnResult(agentType, sessionId, c.turnId(), TurnResult.Status.FAILED, null, "UNKNOWN_AGENT",
                    "No agent definition for " + agentType + (version == null ? "" : " version " + version), 0, 0,
                    BigDecimal.ZERO, version, null), c.replyTo());
            return Effect().none();
        }
        Overrides ov = c.overrides() == null ? Overrides.NONE : c.overrides();
        String promptVersion = ov.promptVersion() != null ? ov.promptVersion() : def.prompt().version();
        if (svc.agents.prompt(def.prompt().id(), promptVersion).isEmpty()) {
            deliverResult(new TurnResult(agentType, sessionId, c.turnId(), TurnResult.Status.FAILED, null, "UNKNOWN_PROMPT",
                    "No prompt " + def.prompt().id() + " version " + promptVersion, 0, 0, BigDecimal.ZERO,
                    def.version(), null), c.replyTo());
            return Effect().none();
        }
        String chosen = ov.model() != null ? ov.model() : def.model().primary();
        if (svc.modelBlocked(chosen)) {
            String fb = ov.model() != null ? null : def.model().fallback();
            if (fb == null || svc.modelBlocked(fb)) {
                deliverResult(new TurnResult(agentType, sessionId, c.turnId(), TurnResult.Status.FAILED, null,
                        "MODEL_BLOCKED", "The model " + chosen + " is blocked by policy and there is no usable fallback",
                        0, 0, BigDecimal.ZERO, def.version(), null), c.replyTo());
                return Effect().none();
            }
            chosen = fb;
        }
        String model = chosen;
        JsonNode input = c.input() == null ? Json.text("") : c.input();
        List<AgentHook> hooks = hooksFor(def, HookPoint.TURN_START);
        if (hooks.isEmpty()) {
            beginTurn(c, def, promptVersion, model, ov, cc, input);
            return Effect().none();
        }
        HookContext hc = hookContext(def, c.turnId(), c.subjectId());
        withHooks(hooks, HookPoint.TURN_START, input, (h, in) -> h.turnStart(hc, in), o -> {
            if (o.stop != null) {
                publish("TurnRefused", Json.object().put("turnId", c.turnId()).put("reason", o.stop.text()));
                deliverResult(new TurnResult(agentType, sessionId, c.turnId(), TurnResult.Status.FAILED, null, "HOOK",
                        o.stop.text(), 0, 0, BigDecimal.ZERO, def.version(), null), c.replyTo());
                return;
            }
            recordHooks(c.turnId(), HookPoint.TURN_START, null, o, input, o.subject);
            beginTurn(c, def, promptVersion, model, ov, cc, o.subject);
        });
        return Effect().none();
    }

    private void beginTurn(StartTurn c, AgentDefinition def, String promptVersion, String model, Overrides ov,
                           CallContext cc, JsonNode input) {
        ObjectNode inputBody = Json.object();
        inputBody.set("input", input);
        PayloadRef ref = PayloadRef.of(inputBody);
        String subject = c.subjectId();
        TurnStarted ev = new TurnStarted(c.turnId(), def.version(), def.prompt().id(), promptVersion, model, ref.id(),
                ref.hash(), subject, c.replyTo() == null ? new ReplyTarget.None() : c.replyTo(), ov, now(), cc,
                def.skillSet());
        storeAndPersist(List.of(ref.payload(subject, inputBody)), List.of(ev), ns -> publish("TurnStarted",
                Json.object().put("turnId", c.turnId()).put("agentVersion", def.version()).put("model", model)
                        .put("skills", String.join(", ", def.skillSet())).put("subjectId", subject)));
    }

    private Effect<SessionEvent, SessionState> onDecide(SessionState s, Decide c) {
        ActiveTurn t = s.turn();
        ToolItem item = t == null ? null : t.tool(c.toolCallId());
        if (item == null || !(item.status() == ToolStatus.AWAITING_APPROVAL || item.status() == ToolStatus.OUTCOME_UNKNOWN)) {
            c.replyTo().tell(new DecisionAck(false, "Nothing is waiting for a decision on call " + c.toolCallId()));
            return Effect().none();
        }
        Decision d = c.decision();
        String by = d.decidedBy() == null ? "unknown" : d.decidedBy();
        List<Payload> payloads = new ArrayList<>();
        List<SessionEvent> events = new ArrayList<>();
        Instant at = now();
        if (item.status() == ToolStatus.AWAITING_APPROVAL) {
            Set<Decision.Kind> allowed = item.mode() == ApprovalMode.PROPOSE_ONLY
                    ? Set.of(Decision.Kind.PERFORMED, Decision.Kind.REJECT)
                    : Set.of(Decision.Kind.APPROVE, Decision.Kind.EDIT_AND_APPROVE, Decision.Kind.REJECT);
            if (!allowed.contains(d.kind())) {
                c.replyTo().tell(new DecisionAck(false, d.kind() + " is not a valid decision here; expected one of " + allowed));
                return Effect().none();
            }
            switch (d.kind()) {
                case APPROVE -> events.add(new ApprovalDecided(t.turnId(), item.toolCallId(), d.kind(), by, d.note(),
                        item.execArgsRef() != null ? item.execArgsRef() : item.argsRef(), null, null, at));
                case EDIT_AND_APPROVE -> {
                    Tool tool = svc.tools.get(item.tool()).orElse(null);
                    List<String> errors = tool == null ? List.of()
                            : SchemaValidator.validate(tool.descriptor().inputSchema(), d.data());
                    if (d.data() == null || !errors.isEmpty()) {
                        c.replyTo().tell(new DecisionAck(false, "Edited arguments are not valid: " + errors));
                        return Effect().none();
                    }
                    PayloadRef ref = PayloadRef.of(d.data());
                    payloads.add(ref.payload(t.subjectId(), d.data()));
                    events.add(new ApprovalDecided(t.turnId(), item.toolCallId(), d.kind(), by, d.note(), ref.id(),
                            null, null, at));
                }
                case REJECT -> {
                    ObjectNode body = Json.object().put("rejected", true)
                            .put("reason", d.note() == null ? "Rejected by " + by : d.note());
                    PayloadRef ref = PayloadRef.of(body);
                    payloads.add(ref.payload(t.subjectId(), body));
                    events.add(new ApprovalDecided(t.turnId(), item.toolCallId(), d.kind(), by, d.note(), null,
                            ref.id(), ref.hash(), at));
                }
                case PERFORMED -> {
                    ObjectNode body = Json.object().put("performedByHuman", true).put("by", by)
                            .put("note", d.note() == null ? "" : d.note());
                    PayloadRef ref = PayloadRef.of(body);
                    payloads.add(ref.payload(t.subjectId(), body));
                    events.add(new ApprovalDecided(t.turnId(), item.toolCallId(), d.kind(), by, d.note(), null,
                            ref.id(), ref.hash(), at));
                }
                default -> throw new IllegalStateException();
            }
        } else {
            Set<Decision.Kind> allowed = Set.of(Decision.Kind.MARK_DONE, Decision.Kind.RETRY, Decision.Kind.FAIL);
            if (!allowed.contains(d.kind())) {
                c.replyTo().tell(new DecisionAck(false, d.kind() + " is not a valid decision here; expected one of " + allowed));
                return Effect().none();
            }
            switch (d.kind()) {
                case MARK_DONE -> {
                    JsonNode body = d.data() == null ? Json.object().put("status", "done").put("confirmedBy", by) : d.data();
                    PayloadRef ref = PayloadRef.of(body);
                    payloads.add(ref.payload(t.subjectId(), body));
                    events.add(new ToolOutcomeResolved(t.turnId(), item.toolCallId(), d.kind(), by, ref.id(), ref.hash(), at));
                }
                case RETRY -> events.add(new ToolOutcomeResolved(t.turnId(), item.toolCallId(), d.kind(), by, null, null, at));
                case FAIL -> {
                    events.add(new ToolOutcomeResolved(t.turnId(), item.toolCallId(), d.kind(), by, null, null, at));
                    events.add(failEvent(t, "TOOL_FAILURE",
                            "Tool " + item.tool() + " marked as failed by " + by + (d.note() == null ? "" : ": " + d.note())));
                }
                default -> throw new IllegalStateException();
            }
        }
        String taskId = item.taskId();
        storeAndPersist(payloads, events, ns -> {
            svc.closeTask(taskId, by);
            c.replyTo().tell(new DecisionAck(true, null));
            publish("Decided", Json.object().put("toolCallId", item.toolCallId()).put("decision", d.kind().name())
                    .put("by", by));
            AgentDefinition hdef = svc.agents.get(agentType, t.agentVersion()).orElse(null);
            if (hdef != null) {
                HookContext hc = hookContext(hdef, t.turnId(), t.subjectId());
                for (AgentHook h : hooksFor(hdef, HookPoint.APPROVAL_DECIDED)) {
                    CompletableFuture.runAsync(() -> h.approvalDecided(hc, item.tool(), d));
                }
            }
            afterTurnEnded(s, ns);
        });
        return Effect().none();
    }

    // ------------------------------------------------------------------------------------------------
    // Recovery
    // ------------------------------------------------------------------------------------------------

    private void onRecovered(SessionState s) {
        svc.activity.publish("session", entityId, "EntityStarted", Json.object()
                .put("agentType", agentType).put("sessionId", sessionId)
                .put("activeTurn", s.turn() == null ? null : s.turn().turnId()));
        Set<String> ids = s.referencedPayloads();
        if (ids.isEmpty()) {
            ctx.getSelf().tell(new Hydrated(Map.of(), Set.of(), null));
        } else {
            ctx.pipeToSelf(svc.payloads.getAll(ids), (m, err) -> new Hydrated(m, ids, err));
        }
    }

    private Effect<SessionEvent, SessionState> onHydrated(SessionState s, Hydrated c) {
        if (c.error() != null) {
            ctx.getLog().warn("Session {} could not read its payloads, retrying: {}", entityId, c.error().toString());
            Set<String> ids = c.requested();
            timers.startSingleTimer("hydrate", new RetryTick(), Duration.ofSeconds(1));
            ctx.pipeToSelf(CompletableFuture.supplyAsync(() -> null,
                            CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS))
                    .thenCompose(x -> svc.payloads.getAll(ids)), (m, err) -> new Hydrated(m, ids, err));
            return Effect().none();
        }
        cache.putAll(c.loaded());
        hydrated = true;
        for (OpenCall oc : s.openCalls()) {
            // Sending again is safe: a session never runs a turn id twice.
            svc.startTurn(oc.agentType(), oc.sessionId(), oc.childTurnId(), cache.get(oc.inputRef()), oc.subjectId(),
                    new ReplyTarget.ToSession(agentType, sessionId, oc.turnId(), null, oc.callId()), Overrides.NONE,
                    oc.callContext());
        }
        Set<String> missing = new HashSet<>(c.requested());
        missing.removeAll(c.loaded().keySet());
        if (!missing.isEmpty() && s.turn() != null) {
            // The data of this session was erased while a turn was open: it cannot continue.
            ActiveTurn t = s.turn();
            return persistNow(List.of(failEvent(t, "ERASED", "The session's data was erased")),
                    ns -> afterTurnEnded(s, ns)).thenUnstashAll();
        }
        drive(s);
        return Effect().unstashAll();
    }

    // ------------------------------------------------------------------------------------------------
    // The driver: decides the next step from the state
    // ------------------------------------------------------------------------------------------------

    private void drive(SessionState s) {
        if (!hydrated || busy != null) return;
        ActiveTurn t = s.turn();
        if (t == null) {
            if (s.wakeRequested() && !s.paused() && !wakeSent) {
                wakeSent = true;
                ctx.getSelf().tell(new StartTurn("wake-" + UUID.randomUUID(), Json.text(
                        "Answers from agents you started have arrived; they are in the conversation above. Continue."),
                        null, new ReplyTarget.None(), Overrides.NONE, null));
                return;
            }
            ctx.setReceiveTimeout(svc.sessionIdleTimeout, new Idle());
            return;
        }
        wakeSent = false;
        ctx.cancelReceiveTimeout();
        if (s.paused()) return;
        AgentDefinition def = svc.agents.get(agentType, t.agentVersion()).orElse(null);
        if (def == null) {
            storeAndPersist(List.of(), List.of(failEvent(t, "UNKNOWN_AGENT",
                    "Agent version " + t.agentVersion() + " is no longer registered")), ns -> afterTurnEnded(s, ns));
            return;
        }
        switch (t.phase()) {
            case READY -> {
                if (t.retryAt() != null && t.retryAt().isAfter(now())) {
                    armRetry(t.retryAt());
                    return;
                }
                if (svc.control.isPaused(agentType)) {
                    storeAndPersist(List.of(), List.of(new SessionPaused(t.turnId(), "agent-type", "agent-type", now())),
                            ns -> svc.registerWaitingSession(agentType, entityId));
                    return;
                }
                if (needsSummary(s, t, def)) {
                    startSummary(s, t, def);
                    return;
                }
                startModelCall(s, t, def);
            }
            case MODEL_IN_FLIGHT -> {
                if (!issued.contains(t.inFlightCallId())) {
                    // Recovery: the call started before a crash and has no recorded result. Make it again.
                    JsonNode req = cache.get(t.inFlightRequestRef());
                    if (req == null) {
                        storeAndPersist(List.of(), List.of(failEvent(t, "ERASED", "The model request was erased")),
                                ns -> afterTurnEnded(s, ns));
                        return;
                    }
                    if (t.replyTo() instanceof ReplyTarget.ToActor a) {
                        a.ref().tell(new AgentReply.DiscardPartial(t.turnId(), t.inFlightCallId()));
                    }
                    issueModelCall(t, def, t.inFlightCallId(), Json.fromJson(req, ModelRequest.class));
                }
            }
            case FINAL -> finishTurn(s, t, def);
            case TOOLS -> {
                // Every call that needs an action gets it, one write at a time; calls that only wait are skipped.
                // An agent that asks for sequential tools handles the first unfinished call only.
                for (ToolItem item : t.tools()) {
                    if (item.status() == ToolStatus.DONE) continue;
                    driveTool(s, t, def, item);
                    if (busy != null || def.sequentialTools()) return;
                }
            }
        }
    }

    private void driveTool(SessionState s, ActiveTurn t, AgentDefinition def, ToolItem item) {
        switch (item.status()) {
            case PENDING -> handleToolRequest(s, t, def, item);
            case AWAITING_APPROVAL -> {
                if (!tasksReopened.contains(item.taskId())) {
                    tasksReopened.add(item.taskId());
                    svc.reopenTask(item.taskId());
                }
                if (item.deadline() != null) {
                    String key = "approval-" + item.toolCallId();
                    if (!timers.isTimerActive(key)) {
                        long ms = Math.max(0, Duration.between(now(), item.deadline()).toMillis());
                        timers.startSingleTimer(key, new ApprovalTimeout(item.toolCallId(), item.deadline()),
                                Duration.ofMillis(ms));
                    }
                }
            }
            case APPROVED -> {
                AgentCall call = def.agentCall(item.tool()).orElse(null);
                String argsRef = item.execArgsRef() == null ? item.argsRef() : item.execArgsRef();
                if (call != null) startAgentCall(s, t, def, item, call, argsRef);
                else startTool(t, def, item, argsRef);
            }
            case WAITING_RETRY -> {
                if (item.retryAt() != null && item.retryAt().isAfter(now())) {
                    timers.startSingleTimer("retry-" + item.toolCallId(), new RetryTick(),
                            Duration.ofMillis(Math.max(10, Duration.between(now(), item.retryAt()).toMillis())));
                } else {
                    startTool(t, def, item, item.execArgsRef());
                }
            }
            case RUNNING -> {
                if (issued.contains(item.callId())) return;
                if (item.isAgentCall()) {
                    // Recovery: send the call again; the called session answers from its record or keeps running.
                    resendAgentCall(t, item);
                    return;
                }
                // Recovery: the call started before a crash and has no recorded result.
                if (item.idempotent()) {
                    issueTool(t, def, item, item.callId(), item.execArgsRef());
                } else {
                    outcomeUnknown(t, item, "The node stopped while the call was running");
                }
            }
            case OUTCOME_UNKNOWN -> {
                if (!tasksReopened.contains(item.taskId())) {
                    tasksReopened.add(item.taskId());
                    svc.reopenTask(item.taskId());
                }
            }
            case DONE -> { }
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Model calls
    // ------------------------------------------------------------------------------------------------

    private void startModelCall(SessionState s, ActiveTurn t, AgentDefinition def) {
        if (t.modelCalls() >= def.maxModelCallsPerTurn()) {
            storeAndPersist(List.of(), List.of(failEvent(t, "STEP_LIMIT",
                    "The turn made " + t.modelCalls() + " model calls without finishing")), ns -> afterTurnEnded(s, ns));
            return;
        }
        PromptTemplate prompt = svc.agents.prompt(t.promptId(), t.promptVersion()).orElse(def.prompt());
        ModelRequest built = buildRequest(s, def, prompt, t.model());
        List<AgentHook> hooks = hooksFor(def, HookPoint.BEFORE_MODEL_CALL);
        if (hooks.isEmpty()) {
            continueModelCall(s, t, def, built);
            return;
        }
        HookContext hc = hookContext(def, t.turnId(), t.subjectId());
        withHooks(hooks, HookPoint.BEFORE_MODEL_CALL, null, (h, x) -> h.beforeModelCall(hc, built), o -> {
            recordHooks(t.turnId(), HookPoint.BEFORE_MODEL_CALL, null, o, null, null);
            if (o.stop != null) {
                storeAndPersist(List.of(), List.of(failEvent(t, "HOOK", "Refused by a hook: " + o.stop.text())),
                        ns -> afterTurnEnded(s, ns));
                return;
            }
            continueModelCall(s, t, def, o.context.length() == 0 ? built : withSystemText(built, o.context.toString()));
        });
    }

    private static ModelRequest withSystemText(ModelRequest r, String text) {
        List<ChatMessage> msgs = new ArrayList<>(r.messages());
        if (!msgs.isEmpty() && msgs.get(0).role() == com.provenmap.durableagents.model.Role.SYSTEM) {
            msgs.set(0, ChatMessage.system(msgs.get(0).content() + text));
        } else {
            msgs.add(0, ChatMessage.system(text.trim()));
        }
        return new ModelRequest(r.model(), msgs, r.tools(), r.outputSchema(), r.maxOutputTokens());
    }

    private void continueModelCall(SessionState s, ActiveTurn t, AgentDefinition def, ModelRequest request) {
        Budget b = svc.budgetFor(def);
        long estIn = estimateTokens(request);
        // Every budget is held by limiting the reply: the input is known before the call, the reply is not, so
        // the call's maximum reply size is cut to what each budget has left. Within the input estimate's error,
        // no call can take a budget over its limit.
        BigDecimal outPerToken = svc.prices.outputPerToken(t.model());
        BigDecimal inputCost = svc.prices.cost(t.model(), new TokenUsage(estIn, 0));
        long maxOut = b.maxTokensPerCall() > 0 ? Math.min(MAX_REPLY_TOKENS, b.maxTokensPerCall() - estIn) : MAX_REPLY_TOKENS;
        String scope = "CALL";
        String why = "The request needs about " + estIn + " tokens; the per-call budget is " + b.maxTokensPerCall();
        if (b.maxSpendPerCall() != null && b.maxSpendPerCall().signum() > 0) {
            long room = replyRoom(b.maxSpendPerCall().subtract(inputCost), outPerToken);
            if (room < maxOut) {
                maxOut = room;
                why = "The call may cost more than its budget of " + b.maxSpendPerCall().toPlainString();
            }
        }
        long sessionTokens = s.inputTokens() + s.outputTokens();
        if (b.maxTokensPerSession() > 0 && b.maxTokensPerSession() - sessionTokens - estIn < maxOut) {
            maxOut = b.maxTokensPerSession() - sessionTokens - estIn;
            scope = "SESSION";
            why = "The session has used " + sessionTokens + " tokens; its budget is " + b.maxTokensPerSession();
        }
        BigDecimal sessionSpend = s.cost().add(s.delegatedCost());
        if (b.maxSpendPerSession() != null && b.maxSpendPerSession().signum() > 0) {
            long room = replyRoom(b.maxSpendPerSession().subtract(sessionSpend).subtract(inputCost), outPerToken);
            if (room < maxOut) {
                maxOut = room;
                scope = "SESSION";
                why = "The session has spent " + sessionSpend.toPlainString() + ", including the agents it called; "
                        + "its budget is " + b.maxSpendPerSession().toPlainString();
            }
        }
        CallContext cc = t.callContext();
        if (cc != null && cc.spendCap() != null) {
            long room = replyRoom(cc.spendCap().subtract(t.totalCost()).subtract(inputCost), outPerToken);
            if (room < maxOut) {
                maxOut = room;
                scope = "CALLER";
                why = "The calling agent allowed this call to spend " + cc.spendCap().toPlainString();
            }
        }
        if (cc != null && cc.tokenCap() > 0 && cc.tokenCap() - t.totalTokens() - estIn < maxOut) {
            maxOut = cc.tokenCap() - t.totalTokens() - estIn;
            scope = "CALLER";
            why = "The calling agent allowed this call " + cc.tokenCap() + " tokens";
        }
        if (maxOut < MIN_REPLY_TOKENS) {
            budgetExceeded(s, t, scope, why);
            return;
        }
        if (b.limitsReplies() || (cc != null && (cc.spendCap() != null || cc.tokenCap() > 0))) {
            request = new ModelRequest(request.model(), request.messages(), request.tools(), request.outputSchema(),
                    (int) maxOut);
        }
        String callId = t.turnId() + ":m" + (s.seq() + 1);
        final ModelRequest req = request;
        final long estTotal = estIn;
        final BigDecimal dayCost = inputCost;
        if (!b.hasDailyLimit()) {
            ctx.getSelf().tell(new BudgetChecked(callId, req, new BudgetEntity.Reservation(callId, true, null, maxOut, false), null,
                    estTotal, dayCost));
        } else {
            busy = "budget";
            ctx.pipeToSelf(svc.reserveDailyBudget(agentType, callId, estIn, inputCost, maxOut, MIN_REPLY_TOKENS, outPerToken, b),
                    (r, err) -> new BudgetChecked(callId, req, r, err, estTotal, dayCost));
            return;
        }
        busy = "budget";
    }

    private Effect<SessionEvent, SessionState> onBudgetChecked(SessionState s, BudgetChecked c) {
        busy = null;
        ActiveTurn t = s.turn();
        if (t == null || t.phase() != Phase.READY) return Effect().unstashAll();
        if (c.error() != null) {
            ctx.getLog().warn("Session {} could not reach the daily budget, retrying: {}", entityId, c.error().toString());
            armRetry(now().plusSeconds(1));
            return Effect().unstashAll();
        }
        if (!c.reservation().granted() && c.reservation().retryLater()) {
            // Other calls hold the room for now; it comes back when they settle.
            armRetry(now().plusMillis(300));
            return Effect().unstashAll();
        }
        if (!c.reservation().granted()) {
            budgetExceeded(s, t, "DAY", c.reservation().reason());
            return Effect().none();
        }
        ModelRequest request = c.request();
        long granted = c.reservation().outTokens();
        if (granted > 0 && (request.maxOutputTokens() == 0 || granted < request.maxOutputTokens())) {
            request = new ModelRequest(request.model(), request.messages(), request.tools(), request.outputSchema(),
                    (int) granted);
        }
        final ModelRequest req = request;
        JsonNode body = Json.toJson(req);
        PayloadRef ref = PayloadRef.of(body);
        cache.put(ref.id(), body);
        ModelCallStarted ev = new ModelCallStarted(t.turnId(), c.callId(), t.model(), t.agentVersion(),
                t.promptVersion(), ref.id(), ref.hash(), t.modelAttempt() + 1, now());
        AgentDefinition def = svc.agents.get(agentType, t.agentVersion()).orElseThrow();
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), List.of(ev), ns -> {
            publish("ModelCallStarted", Json.object().put("turnId", t.turnId()).put("callId", c.callId())
                    .put("model", t.model()).put("attempt", ev.attempt()));
            issueModelCall(ns.turn(), def, c.callId(), req);
        });
        return Effect().none();
    }

    private void issueModelCall(ActiveTurn t, AgentDefinition def, String callId, ModelRequest request) {
        issued.add(callId);
        TokenListener listener = TokenListener.NONE;
        if (t.replyTo() instanceof ReplyTarget.ToActor a) {
            ActorRef<AgentReply> ref = a.ref();
            String turnId = t.turnId();
            listener = token -> ref.tell(new AgentReply.Token(turnId, callId, token));
        }
        Span span = svc.telemetry.startModelCall(agentType, sessionId, request.model());
        long started = System.nanoTime();
        CompletableFuture<ModelResponse> f;
        try {
            f = svc.models.call(request, listener).toCompletableFuture()
                    .orTimeout(def.modelTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            f = CompletableFuture.failedFuture(e);
        }
        ctx.pipeToSelf(f, (r, err) -> {
            TokenUsage u = r == null ? TokenUsage.ZERO : r.usage();
            svc.telemetry.endModelCall(span, agentType, request.model(), u.inputTokens(), u.outputTokens(),
                    r == null ? BigDecimal.ZERO : svc.prices.cost(request.model(), u), started, err);
            return new ModelReplied(callId, r, unwrap(err));
        });
    }

    private Effect<SessionEvent, SessionState> onModelReplied(SessionState s, ModelReplied c) {
        ActiveTurn t = s.turn();
        if (t == null || t.phase() != Phase.MODEL_IN_FLIGHT || !c.callId().equals(t.inFlightCallId())) {
            return Effect().none(); // a reply to a call this turn no longer waits for
        }
        AgentDefinition def = svc.agents.get(agentType, t.agentVersion()).orElseThrow();
        if (c.error() != null) {
            svc.settleDailyBudget(agentType, c.callId(), 0, BigDecimal.ZERO, svc.budgetFor(def));
            onModelFailure(s, t, def, c.callId(), c.error());
            return Effect().none();
        }
        ModelResponse r = c.response();
        String model = r.model() == null ? t.model() : r.model();
        BigDecimal cost = svc.prices.cost(model, r.usage());
        svc.settleDailyBudget(agentType, c.callId(), r.usage().total(), cost, svc.budgetFor(def));
        List<AgentHook> hooks = hooksFor(def, HookPoint.AFTER_MODEL_CALL);
        if (hooks.isEmpty()) {
            recordModelReply(s, t, c, r, model, cost, null);
            return Effect().none();
        }
        HookContext hc = hookContext(def, t.turnId(), t.subjectId());
        withHooks(hooks, HookPoint.AFTER_MODEL_CALL, null, (h, x) -> h.afterModelCall(hc, r), o -> {
            recordHooks(t.turnId(), HookPoint.AFTER_MODEL_CALL, null, o, null, null);
            recordModelReply(s, t, c, r, model, cost, o.stop);
        });
        return Effect().none();
    }

    private void recordModelReply(SessionState s, ActiveTurn t, ModelReplied c, ModelResponse r, String model,
                                  BigDecimal cost, HookDecision refused) {
        JsonNode body = Json.toJson(new ModelResponse(r.text(), r.toolCalls(), r.usage(), model));
        PayloadRef ref = PayloadRef.of(body);
        List<Payload> payloads = new ArrayList<>();
        payloads.add(ref.payload(t.subjectId(), body));
        List<ToolCallRef> calls = new ArrayList<>();
        int n = 0;
        for (ToolCallRequest tc : r.toolCalls()) {
            String id = tc.id() == null || tc.id().isBlank() ? c.callId() + "-t" + n : tc.id();
            JsonNode args = tc.arguments() == null ? Json.object() : tc.arguments();
            PayloadRef argsRef = PayloadRef.of(args);
            payloads.add(argsRef.payload(t.subjectId(), args));
            calls.add(new ToolCallRef(id, tc.name(), argsRef.id(), argsRef.hash()));
            n++;
        }
        ModelCallFinished ev = new ModelCallFinished(t.turnId(), c.callId(), ref.id(), ref.hash(), calls,
                r.usage().inputTokens(), r.usage().outputTokens(), cost, model, now());
        List<SessionEvent> events = new ArrayList<>(List.of(ev));
        if (refused != null) {
            events.add(new TurnFailed(t.turnId(), "HOOK", "Refused by a hook: " + refused.text(),
                    t.inputTokens() + r.usage().inputTokens(), t.outputTokens() + r.usage().outputTokens(),
                    t.cost().add(cost), now()));
        }
        storeAndPersist(payloads, events, ns -> {
            publish("ModelCallFinished", Json.object()
                    .put("turnId", t.turnId()).put("callId", c.callId()).put("model", model)
                    .put("inputTokens", r.usage().inputTokens()).put("outputTokens", r.usage().outputTokens())
                    .put("cost", cost.toPlainString()).put("toolCalls", calls.size()));
            afterTurnEnded(s, ns);
        });
    }

    private void onModelFailure(SessionState s, ActiveTurn t, AgentDefinition def, String callId, Throwable error) {
        boolean retryable = error instanceof TimeoutException
                || (error instanceof ModelException me && me.retryable())
                || !(error instanceof ModelException);
        String kind = error instanceof ModelException me ? me.kind().name()
                : error instanceof TimeoutException ? "TIMEOUT" : "TRANSIENT";
        int attemptsSoFar = t.modelAttempt() + 1;
        String fallback = t.overrides() != null && t.overrides().model() != null ? null : def.model().fallback();
        Instant at = now();
        if (retryable && attemptsSoFar < def.modelRetries().maxAttempts()) {
            Instant retryAt = at.plus(def.modelRetries().backoff(attemptsSoFar));
            storeAndPersist(List.of(), List.of(new ModelCallFailed(t.turnId(), callId, kind, error.getMessage(), true,
                    false, null, retryAt, at)), ns -> publish("ModelCallFailed",
                    Json.object().put("callId", callId).put("kind", kind).put("willRetry", true)));
        } else if (fallback != null && !t.usingFallback() && !svc.modelBlocked(fallback)) {
            storeAndPersist(List.of(), List.of(new ModelCallFailed(t.turnId(), callId, kind, error.getMessage(), true,
                    true, fallback, at, at)), ns -> publish("ModelCallFailed",
                    Json.object().put("callId", callId).put("kind", kind).put("fallback", fallback)));
        } else {
            storeAndPersist(List.of(), List.of(
                    new ModelCallFailed(t.turnId(), callId, kind, error.getMessage(), false, false, null, null, at),
                    failEvent(t, "MODEL_FAILURE", "Model call failed: " + kind + ": " + error.getMessage())),
                    ns -> afterTurnEnded(s, ns));
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Summaries
    // ------------------------------------------------------------------------------------------------

    private boolean needsSummary(SessionState s, ActiveTurn t, AgentDefinition def) {
        int after = def.memory().summariseAfter();
        return after > 0 && t.modelCalls() == 0 && s.history().size() > after && !summaryTried.contains(t.turnId());
    }

    private void startSummary(SessionState s, ActiveTurn t, AgentDefinition def) {
        summaryTried.add(t.turnId());
        List<HistoryItem> h = s.history();
        int keep = Math.max(1, def.memory().keepAfterSummary());
        int cut = Math.max(0, h.size() - keep);
        while (cut > 0 && h.get(cut).kind() != ItemKind.USER) cut--;   // keep whole exchanges
        if (cut <= 1) {
            drive(s);
            return;
        }
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatMessage.system("You summarise conversations for an assistant's own later use. Keep facts, "
                + "decisions, ids and open questions. Write plain text, at most 200 words."));
        msgs.addAll(toMessages(h.subList(0, cut)));
        msgs.add(ChatMessage.user("Summarise the conversation above."));
        ModelRequest req = new ModelRequest(t.model(), sanitize(msgs), List.of(), null, 512);
        busy = "summary";
        int replaced = cut;
        ctx.pipeToSelf(svc.models.call(req).toCompletableFuture()
                        .orTimeout(def.modelTimeout().toMillis(), TimeUnit.MILLISECONDS),
                (r, err) -> new SummaryReplied(t.turnId(), replaced, r, unwrap(err)));
    }

    private Effect<SessionEvent, SessionState> onSummaryReplied(SessionState s, SummaryReplied c) {
        busy = null;
        ActiveTurn t = s.turn();
        if (t == null || !t.turnId().equals(c.turnId())) return Effect().unstashAll();
        if (c.error() != null || c.response() == null || c.response().text() == null) {
            ctx.getLog().info("Session {} could not summarise its history; continuing without a summary", entityId);
            drive(s);
            return Effect().unstashAll();
        }
        ModelResponse r = c.response();
        ObjectNode body = Json.object().put("summary", r.text());
        PayloadRef ref = PayloadRef.of(body);
        String model = r.model() == null ? t.model() : r.model();
        BigDecimal cost = svc.prices.cost(model, r.usage());
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), List.of(new HistorySummarised(t.turnId(), ref.id(),
                        ref.hash(), c.replacedItems(), r.usage().inputTokens(), r.usage().outputTokens(), cost, model, now())),
                ns -> publish("HistorySummarised", Json.object().put("replacedItems", c.replacedItems())));
        return Effect().unstashAll();
    }

    // ------------------------------------------------------------------------------------------------
    // Final answer
    // ------------------------------------------------------------------------------------------------

    private void finishTurn(SessionState s, ActiveTurn t, AgentDefinition def) {
        JsonNode resp = cache.get(t.lastResponseRef());
        String text = resp == null ? null : resp.path("text").isNull() ? null : resp.path("text").asText(null);
        JsonNode output;
        String problem = null;
        if (def.outputSchema() != null) {
            output = Json.parseLenient(text);
            if (output == null) {
                problem = "The answer is not a JSON document.";
            } else {
                List<String> errors = SchemaValidator.validate(def.outputSchema(), output);
                if (!errors.isEmpty()) problem = "The answer does not match the output schema: " + String.join("; ", errors);
            }
        } else {
            output = Json.object().put("text", text == null ? "" : text);
        }
        if (problem == null) {
            for (Guardrail g : def.guardrails()) {
                Guardrail.Result gr = g.check(agentType, output);
                if (gr.outcome() == Guardrail.Outcome.BLOCK) {
                    storeAndPersist(List.of(), List.of(failEvent(t, "GUARDRAIL", "Blocked: " + gr.reason())),
                            ns -> afterTurnEnded(s, ns));
                    return;
                }
                if (gr.outcome() == Guardrail.Outcome.REJECT) {
                    problem = "The answer was not accepted: " + gr.reason();
                    break;
                }
            }
        }
        if (problem == null) {
            List<AgentHook> hooks = hooksFor(def, HookPoint.BEFORE_OUTPUT);
            if (!hooks.isEmpty()) {
                HookContext hc = hookContext(def, t.turnId(), t.subjectId());
                JsonNode out = output;
                withHooks(hooks, HookPoint.BEFORE_OUTPUT, out, (h, x) -> h.beforeOutput(hc, out), o -> {
                    recordHooks(t.turnId(), HookPoint.BEFORE_OUTPUT, null, o, null, null);
                    if (o.stop != null && o.stop.kind() == HookDecision.Kind.BLOCK) {
                        storeAndPersist(List.of(), List.of(failEvent(t, "GUARDRAIL", "Blocked: " + o.stop.text())),
                                ns -> afterTurnEnded(s, ns));
                    } else if (o.stop != null) {
                        rejectOutput(s, t, def, "The answer was not accepted: " + o.stop.text());
                    } else {
                        completeTurn(s, t, out);
                    }
                });
                return;
            }
        }
        if (problem != null) {
            rejectOutput(s, t, def, problem);
            return;
        }
        completeTurn(s, t, output);
    }

    private void rejectOutput(SessionState s, ActiveTurn t, AgentDefinition def, String problem) {
        {
            if (t.outputRetries() >= def.outputRetries()) {
                storeAndPersist(List.of(), List.of(failEvent(t, "INVALID_OUTPUT", problem)), ns -> afterTurnEnded(s, ns));
                return;
            }
            ObjectNode fb = Json.object().put("text", problem + " Reply again"
                    + (def.outputSchema() != null ? " with only a JSON document that matches the schema." : "."));
            PayloadRef ref = PayloadRef.of(fb);
            String reason = problem;
            storeAndPersist(List.of(ref.payload(t.subjectId(), fb)),
                    List.of(new OutputRejected(t.turnId(), problem, ref.id(), ref.hash(), now())),
                    ns -> publish("OutputRejected", Json.object().put("turnId", t.turnId()).put("reason", reason)));
        }
    }

    private void completeTurn(SessionState s, ActiveTurn t, JsonNode output) {
        PayloadRef ref = PayloadRef.of(output);
        TurnCompleted ev = new TurnCompleted(t.turnId(), ref.id(), ref.hash(), t.inputTokens(), t.outputTokens(),
                t.cost(), t.agentVersion(), t.model(), now());
        storeAndPersist(List.of(ref.payload(t.subjectId(), output)), List.of(ev), ns -> afterTurnEnded(s, ns));
    }

    // ------------------------------------------------------------------------------------------------
    // Tool calls
    // ------------------------------------------------------------------------------------------------

    private void handleToolRequest(SessionState s, ActiveTurn t, AgentDefinition def, ToolItem item) {
        if (USE_SKILL.equals(item.tool()) || READ_RESOURCE.equals(item.tool())) {
            handleSkillTool(s, t, def, item);
            return;
        }
        if (svc.toolOff(agentType, item.tool())) {
            toolResultNow(t, item, Json.object().put("error", "The tool " + item.tool()
                    + " is switched off by policy; do not call it again in this conversation"), true);
            return;
        }
        AgentCall call = def.agentCall(item.tool()).orElse(null);
        if (call != null) {
            handleAgentCallRequest(s, t, def, item, call);
            return;
        }
        Tool tool = svc.tools.get(item.tool()).orElse(null);
        ToolGrant grant = grantFor(s, def, item.tool());
        if (tool == null || grant == null) {
            toolResultNow(t, item, Json.object().put("error", "Tool " + item.tool() + " is not available to this agent"), true);
            return;
        }
        JsonNode args = cache.get(item.argsRef());
        List<String> errors = SchemaValidator.validate(tool.descriptor().inputSchema(), args == null ? Json.object() : args);
        if (!errors.isEmpty()) {
            toolResultNow(t, item, Json.object().put("error", "Invalid arguments: " + String.join("; ", errors)), true);
            return;
        }
        withToolHooks(t, def, item, args, (argsRef, askRole) -> {
            JsonNode a = cache.get(argsRef);
            if (askRole == null && tool.descriptor().readOnly()) {
                startTool(t, def, item, argsRef);
                return;
            }
            ApprovalRule rule = askRole != null ? ApprovalRule.always(askRole) : svc.approvals.ruleFor(agentType,
                    item.tool(), grant.approval() == null ? ApprovalRule.never() : grant.approval());
            if (!needsApproval(def, rule, item, a)) {
                startTool(t, def, item, argsRef);
                return;
            }
            requestApproval(t, item, tool.descriptor().description(), rule, a, argsRef);
        });
    }

    /**
     * Runs the BEFORE_TOOL_CALL hooks, then {@code then} with the arguments to use (their payload id) and the role a
     * hook asked to approve, if any. A denied call gets its result here and {@code then} does not run.
     */
    private void withToolHooks(ActiveTurn t, AgentDefinition def, ToolItem item, JsonNode args,
                               java.util.function.BiConsumer<String, String> then) {
        List<AgentHook> hooks = hooksFor(def, HookPoint.BEFORE_TOOL_CALL);
        if (hooks.isEmpty()) {
            then.accept(item.argsRef(), null);
            return;
        }
        HookContext hc = hookContext(def, t.turnId(), t.subjectId());
        withHooks(hooks, HookPoint.BEFORE_TOOL_CALL, args, (h, a) -> h.beforeToolCall(hc, item.tool(), a), o -> {
            recordHooks(t.turnId(), HookPoint.BEFORE_TOOL_CALL, item.toolCallId(), o, args, o.subject);
            if (o.stop != null) {
                toolResultNow(t, item, Json.object().put("error", o.stop.text() == null ? "Not allowed" : o.stop.text())
                        .put("deniedBy", "hook"), true);
                return;
            }
            String argsRef = item.argsRef();
            if (o.replaced) {
                PayloadRef ref = PayloadRef.of(o.subject);
                pendingHookPayloads.add(ref.payload(t.subjectId(), o.subject));
                cache.put(ref.id(), o.subject);
                argsRef = ref.id();
            }
            then.accept(argsRef, o.askRole);
        });
    }

    private boolean needsApproval(AgentDefinition def, ApprovalRule rule, ToolItem item, JsonNode args) {
        return switch (rule.mode()) {
            case NEVER_ASK -> false;
            case ALWAYS_ASK, PROPOSE_ONLY -> true;
            case ASK_ABOVE_LIMIT -> {
                ObjectNode ctxDoc = Json.object();
                ctxDoc.set("args", args);
                ctxDoc.set("limits", svc.approvals.limits(agentType));
                ctxDoc.set("settings", svc.skillSettings(def));
                try {
                    yield rule.condition() == null || svc.expressions.evaluateBoolean(rule.condition(), ctxDoc);
                } catch (RuntimeException e) {
                    ctx.getLog().warn("Approval condition of {} failed, asking a person: {}", item.tool(), e.getMessage());
                    yield true;
                }
            }
        };
    }

    private void requestApproval(ActiveTurn t, ToolItem item, String toolDescription, ApprovalRule rule, JsonNode args,
                                 String argsRef) {
        String taskId = taskId(entityId, item.toolCallId());
        JsonNode resp = cache.get(t.lastResponseRef());
        ObjectNode details = Json.object().put("agentType", agentType).put("sessionId", sessionId)
                .put("tool", item.tool()).put("toolDescription", toolDescription)
                .put("mode", rule.mode().name());
        details.set("args", args);
        details.put("reason", resp == null ? "" : resp.path("text").asText(""));
        // The turn and the rule that asked, so a person deciding can see why: the console explains it from these.
        details.put("turnId", t.turnId()).put("toolCallId", item.toolCallId());
        ObjectNode asked = details.putObject("rule").put("mode", rule.mode().name()).put("condition", rule.condition())
                .put("role", rule.role()).put("escalateTo", rule.escalateTo());
        if (rule.timeout() != null) asked.put("timeoutSeconds", rule.timeout().toSeconds());
        if (rule.condition() != null) {
            asked.set("limits", svc.approvals.limits(agentType));
            svc.agents.get(agentType, t.agentVersion()).ifPresent(d -> asked.set("settings", svc.skillSettings(d)));
        }
        PayloadRef ref = PayloadRef.of(details);
        Instant at = now();
        Instant deadline = rule.timeout() == null ? null : at.plus(rule.timeout());
        String role = rule.role() == null ? "operator" : rule.role();
        ApprovalRequested ev = new ApprovalRequested(t.turnId(), item.toolCallId(), item.tool(), taskId, rule.mode(),
                role, rule.escalateTo(), rule.timeout() == null ? null : rule.timeout().toMillis(), deadline, ref.id(), at,
                argsRef.equals(item.argsRef()) ? null : argsRef);
        HumanTask task = new HumanTask(taskId,
                rule.mode() == ApprovalMode.PROPOSE_ONLY ? HumanTask.Kind.PROPOSAL : HumanTask.Kind.APPROVAL, role,
                (rule.mode() == ApprovalMode.PROPOSE_ONLY ? "Proposed: " : "Approve: ") + item.tool() + " (" + agentType + ")",
                ref.id(), t.subjectId(), "agent:" + agentType + "/" + sessionId, at, deadline,
                rule.mode() == ApprovalMode.PROPOSE_ONLY ? List.of(Decision.Kind.PERFORMED, Decision.Kind.REJECT)
                        : List.of(Decision.Kind.APPROVE, Decision.Kind.EDIT_AND_APPROVE, Decision.Kind.REJECT));
        storeAndPersist(List.of(ref.payload(t.subjectId(), details)), List.of(ev), ns -> {
            tasksReopened.add(taskId);
            svc.openTask(task);
            if (t.replyTo() instanceof ReplyTarget.ToActor a) {
                a.ref().tell(new AgentReply.ApprovalPending(t.turnId(), taskId, item.tool()));
            }
            publish("ApprovalRequested", Json.object().put("turnId", t.turnId()).put("tool", item.tool())
                    .put("taskId", taskId).put("role", role).put("mode", rule.mode().name()));
        });
    }

    private void toolResultNow(ActiveTurn t, ToolItem item, JsonNode body, boolean isError) {
        PayloadRef ref = PayloadRef.of(body);
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), List.of(new ToolCallFinished(t.turnId(),
                item.toolCallId(), null, item.tool(), ref.id(), ref.hash(), isError, now())),
                ns -> publish("ToolCallFinished", Json.object().put("tool", item.tool()).put("isError", isError)));
    }

    private void startTool(ActiveTurn t, AgentDefinition def, ToolItem item, String execArgsRef) {
        Tool tool = svc.tools.get(item.tool()).orElse(null);
        if (tool == null) {
            toolResultNow(t, item, Json.object().put("error", "Tool " + item.tool() + " is not available"), true);
            return;
        }
        // The runtime is stopping: the call is not started, and is made after the session starts again.
        if (svc.draining()) return;
        String callId = item.toolCallId() + "#" + (item.attempt() + 1);
        String idemKey = entityId + "/" + t.turnId() + "/" + item.toolCallId();
        // Safe to run again after a crash or a timeout: the receiver ignores a repeated key, or the tool only reads.
        boolean idempotent = tool.descriptor().repeatable();
        ToolCallStarted ev = new ToolCallStarted(t.turnId(), item.toolCallId(), callId, item.tool(), idemKey, idempotent,
                execArgsRef, item.attempt(), now());
        storeAndPersist(List.of(), List.of(ev), ns -> {
            publish("ToolCallStarted", Json.object().put("turnId", t.turnId()).put("tool", item.tool())
                    .put("callId", callId).put("idempotent", idempotent)
                    .put("from", "agent:" + agentType).put("to", "tool:" + item.tool()));
            issueTool(ns.turn(), def, ns.turn().tool(item.toolCallId()), callId, execArgsRef);
        });
    }

    private void issueTool(ActiveTurn t, AgentDefinition def, ToolItem item, String callId, String execArgsRef) {
        issued.add(callId);
        Tool tool = svc.tools.get(item.tool()).orElseThrow();
        JsonNode args = cache.get(execArgsRef);
        String idemKey = entityId + "/" + t.turnId() + "/" + item.toolCallId();
        ToolInvocation inv = new ToolInvocation(item.tool(), args, idemKey, "agent:" + agentType, t.subjectId());
        Span span = svc.telemetry.startToolCall("agent:" + agentType, item.tool());
        long started = System.nanoTime();
        CompletableFuture<JsonNode> f;
        // Counted from before the call: a tool that does its work on this thread returns only when it is done.
        svc.toolCallBegan();
        try {
            f = tool.invoke(inv).toCompletableFuture().orTimeout(def.toolTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            f = CompletableFuture.failedFuture(e);
        }
        f.whenComplete((r, err) -> svc.toolCallEnded());
        String toolCallId = item.toolCallId();
        ctx.pipeToSelf(f, (r, err) -> {
            svc.telemetry.endToolCall(span, item.tool(), started, err);
            return new ToolReplied(toolCallId, callId, r, unwrap(err));
        });
    }

    private Effect<SessionEvent, SessionState> onToolReplied(SessionState s, ToolReplied c) {
        ActiveTurn t = s.turn();
        ToolItem item = t == null ? null : t.tool(c.toolCallId());
        if (item == null || item.status() != ToolStatus.RUNNING || !c.callId().equals(item.callId())) {
            return Effect().none();
        }
        AgentDefinition def = svc.agents.get(agentType, t.agentVersion()).orElseThrow();
        Throwable err = c.error();
        if (err == null) {
            JsonNode body = c.result() == null ? Json.object() : c.result();
            List<AgentHook> hooks = hooksFor(def, HookPoint.AFTER_TOOL_CALL);
            if (hooks.isEmpty()) {
                finishToolCall(t, item, c.callId(), body);
                return Effect().none();
            }
            HookContext hc = hookContext(def, t.turnId(), t.subjectId());
            JsonNode args = cache.get(item.execArgsRef());
            withHooks(hooks, HookPoint.AFTER_TOOL_CALL, body, (h, res) -> h.afterToolCall(hc, item.tool(), args, res), o -> {
                recordHooks(t.turnId(), HookPoint.AFTER_TOOL_CALL, item.toolCallId(), o, body, o.subject);
                finishToolCall(t, item, c.callId(), o.subject);
            });
            return Effect().none();
        }
        if (err instanceof ToolException te && te.kind() == ToolException.Kind.REJECTED) {
            JsonNode body = Json.object().put("error", te.getMessage());
            PayloadRef ref = PayloadRef.of(body);
            storeAndPersist(List.of(ref.payload(t.subjectId(), body)), List.of(new ToolCallFinished(t.turnId(),
                    item.toolCallId(), c.callId(), item.tool(), ref.id(), ref.hash(), true, now())),
                    ns -> publish("ToolCallFinished", Json.object().put("tool", item.tool()).put("isError", true)));
            return Effect().none();
        }
        if (err instanceof TimeoutException && !item.idempotent()) {
            // The call may have taken effect; only a person can tell.
            outcomeUnknown(t, item, "The call timed out after " + def.toolTimeout().toSeconds() + "s");
            return Effect().none();
        }
        boolean retryable = err instanceof TimeoutException
                || (err instanceof ToolException te2 && te2.kind() == ToolException.Kind.TRANSIENT);
        String kind = err instanceof ToolException te3 ? te3.kind().name()
                : err instanceof TimeoutException ? "TIMEOUT" : "FATAL";
        int attemptsSoFar = item.attempt() + 1;
        Instant at = now();
        if (retryable && attemptsSoFar < def.toolRetries().maxAttempts()) {
            Instant retryAt = at.plus(def.toolRetries().backoff(attemptsSoFar));
            storeAndPersist(List.of(), List.of(new ToolCallFailed(t.turnId(), item.toolCallId(), c.callId(), item.tool(),
                    kind, err.getMessage(), true, retryAt, at)), ns -> publish("ToolCallFailed",
                    Json.object().put("tool", item.tool()).put("kind", kind).put("willRetry", true)));
        } else {
            storeAndPersist(List.of(), List.of(
                    new ToolCallFailed(t.turnId(), item.toolCallId(), c.callId(), item.tool(), kind, err.getMessage(),
                            false, null, at),
                    failEvent(t, "TOOL_FAILURE", "Tool " + item.tool() + " failed: " + kind + ": " + err.getMessage())),
                    ns -> afterTurnEnded(s, ns));
        }
        return Effect().none();
    }

    private void finishToolCall(ActiveTurn t, ToolItem item, String callId, JsonNode body) {
        PayloadRef ref = PayloadRef.of(body);
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), List.of(new ToolCallFinished(t.turnId(),
                item.toolCallId(), callId, item.tool(), ref.id(), ref.hash(), false, now())),
                ns -> publish("ToolCallFinished", Json.object().put("tool", item.tool()).put("isError", false)));
    }

    private void outcomeUnknown(ActiveTurn t, ToolItem item, String reason) {
        String taskId = taskId(entityId, item.toolCallId());
        ObjectNode details = Json.object().put("agentType", agentType).put("sessionId", sessionId)
                .put("tool", item.tool()).put("reason", reason)
                .put("idempotencyKey", entityId + "/" + t.turnId() + "/" + item.toolCallId());
        details.set("args", cache.get(item.execArgsRef()));
        PayloadRef ref = PayloadRef.of(details);
        Instant at = now();
        HumanTask task = new HumanTask(taskId, HumanTask.Kind.OUTCOME_UNKNOWN, "operator",
                "Did " + item.tool() + " take effect? (" + agentType + ")", ref.id(), t.subjectId(),
                "agent:" + agentType + "/" + sessionId, at, null,
                List.of(Decision.Kind.MARK_DONE, Decision.Kind.RETRY, Decision.Kind.FAIL));
        storeAndPersist(List.of(ref.payload(t.subjectId(), details)), List.of(new ToolOutcomeUnknown(t.turnId(),
                item.toolCallId(), item.callId(), item.tool(), taskId, ref.id(), reason, at)), ns -> {
            tasksReopened.add(taskId);
            svc.openTask(task);
            if (t.replyTo() instanceof ReplyTarget.ToActor a) {
                a.ref().tell(new AgentReply.ApprovalPending(t.turnId(), taskId, item.tool()));
            }
            publish("ToolOutcomeUnknown", Json.object().put("tool", item.tool()).put("taskId", taskId));
        });
    }

    private Effect<SessionEvent, SessionState> onApprovalTimeout(SessionState s, ApprovalTimeout c) {
        ActiveTurn t = s.turn();
        ToolItem item = t == null ? null : t.tool(c.toolCallId());
        if (item == null || item.status() != ToolStatus.AWAITING_APPROVAL || item.deadline() == null
                || !item.deadline().equals(c.deadline())) {
            return Effect().none();
        }
        if (busy != null || !hydrated) {
            timers.startSingleTimer("approval-" + item.toolCallId(), c, Duration.ofMillis(200));
            return Effect().none();
        }
        Instant at = now();
        if (item.escalateTo() != null && !item.escalated()) {
            Instant deadline = item.timeoutMillis() == null ? null : at.plusMillis(item.timeoutMillis());
            String role = item.escalateTo();
            String taskId = item.taskId();
            storeAndPersist(List.of(), List.of(new ApprovalEscalated(t.turnId(), item.toolCallId(), role, deadline, at)),
                    ns -> {
                        svc.escalateTask(taskId, role, deadline);
                        publish("ApprovalEscalated", Json.object().put("taskId", taskId).put("role", role));
                    });
            return Effect().none();
        }
        ObjectNode body = Json.object().put("rejected", true).put("reason", "No decision before the deadline");
        PayloadRef ref = PayloadRef.of(body);
        String taskId = item.taskId();
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), List.of(new ApprovalDecided(t.turnId(),
                item.toolCallId(), Decision.Kind.REJECT, "system:timeout", "No decision before the deadline", null,
                ref.id(), ref.hash(), at)), ns -> svc.closeTask(taskId, "system:timeout"));
        return Effect().none();
    }


    // ------------------------------------------------------------------------------------------------
    // Calls to other agents
    // ------------------------------------------------------------------------------------------------

    /** The input schema callers use when the called agent declares none. */
    static final JsonNode DEFAULT_AGENT_INPUT = Json.parse("""
            {"type":"object","properties":{"request":{"type":"string","description":"What you need from this agent"}},
             "required":["request"]}""");

    private JsonNode agentInputSchema(AgentCall call, AgentDefinition target) {
        JsonNode base = target != null && target.inputSchema() != null ? target.inputSchema() : DEFAULT_AGENT_INPUT;
        if (call.capability() == null || call.pick() != AgentCall.Pick.MODEL) return base;
        ObjectNode schema = base.deepCopy();
        ObjectNode props = schema.has("properties") ? (ObjectNode) schema.get("properties") : schema.putObject("properties");
        ObjectNode agent = props.putObject("agent").put("type", "string")
                .put("description", "Which agent to ask");
        var en = agent.putArray("enum");
        for (String a : agentsWithCapability(call.capability())) en.add(a);
        var req = schema.has("required") ? (com.fasterxml.jackson.databind.node.ArrayNode) schema.get("required")
                : schema.putArray("required");
        req.add("agent");
        return schema;
    }

    private List<String> agentsWithCapability(String capability) {
        List<String> out = new ArrayList<>();
        for (String type : new java.util.TreeSet<>(svc.agents.types())) {
            AgentDefinition d = latestDefinition(type);
            if (d != null && d.hasCapability(capability)) out.add(type);
        }
        return out;
    }

    private AgentDefinition latestDefinition(String type) {
        String v = svc.control.activeVersion(type);
        return v == null ? svc.agents.latest(type).orElse(null) : svc.agents.get(type, v).orElse(null);
    }

    private ToolSpec agentToolSpec(AgentCall call) {
        AgentDefinition target = call.agentType() == null ? null : latestDefinition(call.agentType());
        String desc = call.description();
        if (desc == null || desc.isBlank()) {
            if (target != null) {
                desc = "Ask the " + target.type() + " agent. " + (target.purpose() == null ? "" : target.purpose());
            } else {
                desc = "Ask an agent with the " + call.capability() + " capability: "
                        + String.join(", ", agentsWithCapability(call.capability())) + ".";
            }
        }
        desc = switch (call.mode()) {
            case CALL -> desc + " Returns the agent's answer.";
            case START -> desc + " Starts the agent and returns at once; its answer arrives later as a message.";
            case HANDOFF -> desc + " Hands the whole conversation to the agent; you will not speak again in this turn.";
        };
        return new ToolSpec(call.name(), desc.trim(), agentInputSchema(call, target));
    }

    /** The agent a call goes to, or an error message for the model. */
    private record Target(String agentType, String error) {}

    private Target resolveTarget(AgentCall call, JsonNode args) {
        if (call.agentType() != null) {
            return latestDefinition(call.agentType()) == null
                    ? new Target(null, "No agent named " + call.agentType() + " is registered")
                    : new Target(call.agentType(), null);
        }
        List<String> candidates = agentsWithCapability(call.capability());
        if (candidates.isEmpty()) return new Target(null, "No agent has the capability " + call.capability());
        return switch (call.pick()) {
            case MODEL -> {
                String named = args == null ? null : args.path("agent").asText(null);
                yield named != null && candidates.contains(named) ? new Target(named, null)
                        : new Target(null, "Name one of these agents in 'agent': " + String.join(", ", candidates));
            }
            case FIRST -> new Target(candidates.get(0), null);
            case LEAST_BUSY -> {
                String best = candidates.get(0);
                long load = Long.MAX_VALUE;
                for (String c : candidates) {
                    long l = svc.presence.workload(com.provenmap.durableagents.participant.ParticipantId.agent(c));
                    if (l < load) {
                        load = l;
                        best = c;
                    }
                }
                yield new Target(best, null);
            }
        };
    }

    private String childSessionId(AgentCall call, ActiveTurn t, ToolItem item, JsonNode args) {
        return switch (call.session()) {
            case FRESH -> "call-" + PayloadRef.of(Json.text(entityId + "/" + t.turnId() + "/" + item.toolCallId()))
                    .hash().substring(0, 16);
            case PER_CALLER -> "from-" + agentType + "-" + sessionId;
            case NAMED -> {
                ObjectNode doc = Json.object();
                doc.set("args", args);
                doc.put("subjectId", t.subjectId()).put("caller", entityId);
                JsonNode v = svc.expressions.evaluate(call.sessionExpr(), doc);
                if (v == null || v.isNull() || v.isMissingNode() || v.asText().isBlank()) {
                    throw new IllegalArgumentException("The session expression gave no session id");
                }
                yield v.asText();
            }
        };
    }

    private void handleAgentCallRequest(SessionState s, ActiveTurn t, AgentDefinition def, ToolItem item, AgentCall call) {
        JsonNode args = cache.get(item.argsRef());
        if (args == null) args = Json.object();
        Target target = resolveTarget(call, args);
        if (target.error() != null) {
            toolResultNow(t, item, Json.object().put("error", target.error()), true);
            return;
        }
        AgentDefinition targetDef = latestDefinition(target.agentType());
        List<String> errors = SchemaValidator.validate(agentInputSchema(call, targetDef), args);
        if (!errors.isEmpty()) {
            toolResultNow(t, item, Json.object().put("error", "Invalid arguments: " + String.join("; ", errors)), true);
            return;
        }
        withToolHooks(t, def, item, args, (argsRef, askRole) -> {
            JsonNode a = cache.get(argsRef);
            ApprovalRule rule = askRole != null ? ApprovalRule.always(askRole)
                    : svc.agentCallRule(agentType, item.tool(), call.approvalOrNever());
            if (needsApproval(def, rule, item, a)) {
                String what = (call.mode() == AgentCall.Mode.HANDOFF ? "Hand the conversation to " : "Ask ")
                        + target.agentType() + (targetDef.purpose() == null ? "" : ": " + targetDef.purpose());
                requestApproval(t, item, what, rule, a, argsRef);
                return;
            }
            startAgentCall(s, t, def, item, call, argsRef);
        });
    }

    private void startAgentCall(SessionState s, ActiveTurn t, AgentDefinition def, ToolItem item, AgentCall call,
                                String argsRef) {
        JsonNode args = cache.get(argsRef);
        if (args == null) args = Json.object();
        Target target = resolveTarget(call, args);
        if (target.error() != null) {
            toolResultNow(t, item, Json.object().put("error", target.error()), true);
            return;
        }
        String childSession;
        try {
            childSession = childSessionId(call, t, item, args);
        } catch (RuntimeException e) {
            toolResultNow(t, item, Json.object().put("error", "Could not choose a session: " + e.getMessage()), true);
            return;
        }
        String childEntity = AgentSessionEntity.entityId(target.agentType(), childSession);
        CallContext parent = t.callContext();
        int depthAfter = (parent == null ? 0 : parent.depth()) + 1;
        int maxDepth = parent == null ? call.maxDepthOrDefault() : Math.min(parent.maxDepth(), call.maxDepthOrDefault());
        if (childEntity.equals(entityId) || (parent != null && parent.contains(childEntity))) {
            toolResultNow(t, item, Json.object().put("error", "Refused: " + target.agentType()
                    + " session " + childSession + " is already in this chain of calls").put("failureKind", "CALL_REFUSED"), true);
            return;
        }
        if (depthAfter > maxDepth) {
            toolResultNow(t, item, Json.object().put("error", "Refused: the chain of calls would be longer than "
                    + maxDepth).put("failureKind", "CALL_REFUSED"), true);
            return;
        }
        if (call.mode() == AgentCall.Mode.CALL) {
            long open = t.tools().stream().filter(i -> i.status() == ToolStatus.RUNNING && i.isAgentCall()
                    && i.tool().equals(item.tool())).count();
            if (open >= call.maxConcurrentOrDefault()) return; // waits until one of them answers
        }
        // The called turn's input: the arguments, without the agent's name, and the context asked for.
        ObjectNode input = args.isObject() ? ((ObjectNode) args).deepCopy() : Json.object();
        if (call.capability() != null && call.pick() == AgentCall.Pick.MODEL) input.remove("agent");
        if (call.context() != AgentCall.Context.NONE) {
            List<ChatMessage> msgs = toMessages(s.history());
            if (call.context() == AgentCall.Context.LAST && msgs.size() > call.contextItems()) {
                msgs = msgs.subList(msgs.size() - call.contextItems(), msgs.size());
            }
            var arr = input.putArray("context");
            for (ChatMessage m : msgs) {
                if (m.content() == null || m.content().isBlank()) continue;
                arr.addObject().put("role", m.role().name().toLowerCase()).put("text", m.content());
            }
        }
        PayloadRef inRef = PayloadRef.of(input);
        BigDecimal spendLeft = call.maxSpend();
        long tokensLeft = call.maxTokens();
        if (parent != null && parent.spendCap() != null) {
            BigDecimal left = parent.spendCap().subtract(t.totalCost());
            spendLeft = spendLeft == null ? left : spendLeft.min(left);
        }
        if (parent != null && parent.tokenCap() > 0) {
            long left = parent.tokenCap() - t.totalTokens();
            tokensLeft = tokensLeft <= 0 ? left : Math.min(tokensLeft, left);
        }
        if ((spendLeft != null && spendLeft.signum() <= 0) || (tokensLeft < 0)) {
            toolResultNow(t, item, Json.object().put("error", "Refused: no budget left for the call")
                    .put("failureKind", "BUDGET"), true);
            return;
        }
        CallContext cc = CallContext.below(parent, entityId, entityId + "/" + t.turnId() + "/" + item.toolCallId(),
                call.maxDepthOrDefault(), spendLeft, Math.max(0, tokensLeft));
        String childTurnId = agentType + ":" + sessionId + "/" + t.turnId() + "/" + item.toolCallId();
        String callId = item.toolCallId() + "#a" + (item.attempt() + 1);
        Overrides ov = call.overrides() == null ? Overrides.NONE : call.overrides();
        Instant at = now();
        String to = target.agentType();
        switch (call.mode()) {
            case CALL -> {
                Instant timeoutAt = at.plus(call.timeoutOrDefault());
                AgentCallStarted ev = new AgentCallStarted(t.turnId(), item.toolCallId(), callId, item.tool(), to,
                        childSession, childTurnId, "CALL", timeoutAt, inRef.id(), cc, at);
                storeAndPersist(List.of(inRef.payload(t.subjectId(), input)), List.of(ev), ns -> {
                    issued.add(callId);
                    svc.startTurn(to, childSession, childTurnId, input, t.subjectId(),
                            new ReplyTarget.ToSession(agentType, sessionId, t.turnId(), item.toolCallId(), callId), ov, cc);
                    armAgentTimeout(item.toolCallId(), callId, timeoutAt);
                    publish("AgentCallStarted", agentCallActivity(t, item, to, childSession, childTurnId, "CALL"));
                });
            }
            case START -> {
                ObjectNode body = Json.object().put("callId", callId).put("status", "started").put("agent", to)
                        .put("sessionId", childSession);
                PayloadRef ref = PayloadRef.of(body);
                AgentCallStarted ev = new AgentCallStarted(t.turnId(), item.toolCallId(), callId, item.tool(), to,
                        childSession, childTurnId, "START", null, inRef.id(), cc, at);
                storeAndPersist(List.of(inRef.payload(t.subjectId(), input), ref.payload(t.subjectId(), body)),
                        List.of(ev, new ToolCallFinished(t.turnId(), item.toolCallId(), callId, item.tool(), ref.id(),
                                ref.hash(), false, at)), ns -> {
                            svc.startTurn(to, childSession, childTurnId, input, t.subjectId(),
                                    new ReplyTarget.ToSession(agentType, sessionId, t.turnId(), null, callId), ov, cc);
                            publish("AgentCallStarted", agentCallActivity(t, item, to, childSession, childTurnId, "START"));
                        });
            }
            case HANDOFF -> {
                // Send first, then record: a crash in between sends the same turn again, which the other session
                // ignores or answers from its record.
                svc.startTurn(to, childSession, childTurnId, input, t.subjectId(), t.replyTo(), ov, cc);
                ObjectNode body = Json.object().put("handedOffTo", to).put("sessionId", childSession);
                PayloadRef ref = PayloadRef.of(body);
                TurnHandedOff ev = new TurnHandedOff(t.turnId(), item.toolCallId(), item.tool(), to, childSession,
                        childTurnId, ref.id(), ref.hash(), t.inputTokens(), t.outputTokens(), t.cost(), at);
                storeAndPersist(List.of(inRef.payload(t.subjectId(), input), ref.payload(t.subjectId(), body)),
                        List.of(ev), ns -> {
                            publish("TurnHandedOff", agentCallActivity(t, item, to, childSession, childTurnId, "HANDOFF"));
                            afterTurnEnded(s, ns);
                        });
            }
        }
    }

    private ObjectNode agentCallActivity(ActiveTurn t, ToolItem item, String to, String childSession,
                                         String childTurnId, String mode) {
        return Json.object().put("turnId", t.turnId()).put("tool", item.tool()).put("mode", mode)
                .put("from", "agent:" + agentType).put("to", "agent:" + to)
                .put("toSession", to + "|" + childSession).put("childTurnId", childTurnId);
    }

    private void resendAgentCall(ActiveTurn t, ToolItem item) {
        AgentCallRef call = item.call();
        issued.add(item.callId());
        svc.startTurn(call.agentType(), call.sessionId(), call.childTurnId(), cache.get(call.inputRef()), t.subjectId(),
                new ReplyTarget.ToSession(agentType, sessionId, t.turnId(), item.toolCallId(), item.callId()),
                Overrides.NONE, call.callContext());
        if (call.timeoutAt() != null) armAgentTimeout(item.toolCallId(), item.callId(), call.timeoutAt());
    }

    private void armAgentTimeout(String toolCallId, String callId, Instant at) {
        long ms = Math.max(10, Duration.between(now(), at).toMillis());
        timers.startSingleTimer("agentcall-" + toolCallId, new AgentCallTimedOut(toolCallId, callId), Duration.ofMillis(ms));
    }

    private static JsonNode agentResultBody(TurnResult r) {
        if (r.completed()) return r.output() == null ? Json.object() : r.output();
        return Json.object().put("error", r.message() == null ? "The agent did not answer" : r.message())
                .put("failureKind", r.failureKind() == null ? r.status().name() : r.failureKind());
    }

    private Effect<SessionEvent, SessionState> onAgentCallFinished(SessionState s, AgentCallFinished c) {
        TurnResult r = c.result();
        Instant at = now();
        if (c.toolCallId() == null) {
            OpenCall oc = s.openCall(c.callId());
            if (oc == null) return Effect().none(); // already arrived
            AgentDefinition def = latestDefinition(agentType);
            boolean wake = def != null && def.agentCall(oc.tool()).map(AgentCall::wake).orElse(false);
            JsonNode body = agentResultBody(r);
            PayloadRef ref = PayloadRef.of(body);
            storeAndPersist(List.of(ref.payload(oc.subjectId(), body)), List.of(
                    new DelegatedCostAdded(oc.turnId(), null, r.inputTokens(), r.outputTokens(), r.totalCost(), at),
                    new AgentResultArrived(oc.turnId(), oc.callId(), oc.agentType(), ref.id(), ref.hash(), wake, at)),
                    ns -> publish("AgentResultArrived", Json.object().put("callId", oc.callId())
                            .put("from", "agent:" + oc.agentType()).put("to", "agent:" + agentType)
                            .put("status", r.status().name())));
            return Effect().none();
        }
        ActiveTurn t = s.turn();
        ToolItem item = t == null || !t.turnId().equals(c.turnId()) ? null : t.tool(c.toolCallId());
        if (item == null || item.status() != ToolStatus.RUNNING || !item.isAgentCall() || !c.callId().equals(item.callId())) {
            return Effect().none(); // an answer this turn no longer waits for
        }
        timers.cancel("agentcall-" + item.toolCallId());
        JsonNode body = agentResultBody(r);
        PayloadRef ref = PayloadRef.of(body);
        List<SessionEvent> events = new ArrayList<>();
        events.add(new DelegatedCostAdded(t.turnId(), item.toolCallId(), r.inputTokens(), r.outputTokens(),
                r.totalCost(), at));
        events.add(new ToolCallFinished(t.turnId(), item.toolCallId(), c.callId(), item.tool(), ref.id(), ref.hash(),
                !r.completed(), at));
        AgentDefinition def = svc.agents.get(agentType, t.agentVersion()).orElse(null);
        boolean failTurn = !r.completed() && def != null
                && def.agentCall(item.tool()).map(AgentCall::failTurn).orElse(false);
        if (failTurn) {
            events.add(failEvent(t, "TOOL_FAILURE", "Agent " + item.call().agentType() + " failed: " + r.message()));
        }
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), events, ns -> {
            publish("AgentCallFinished", Json.object().put("tool", item.tool()).put("status", r.status().name())
                    .put("from", "agent:" + item.call().agentType()).put("to", "agent:" + agentType)
                    .put("cost", r.totalCost().toPlainString()));
            afterTurnEnded(s, ns);
        });
        return Effect().none();
    }

    private Effect<SessionEvent, SessionState> onAgentCallTimedOut(SessionState s, AgentCallTimedOut c) {
        ActiveTurn t = s.turn();
        ToolItem item = t == null ? null : t.tool(c.toolCallId());
        if (item == null || item.status() != ToolStatus.RUNNING || !item.isAgentCall() || !c.callId().equals(item.callId())) {
            return Effect().none();
        }
        AgentCallRef call = item.call();
        svc.cancelTurn(call.agentType(), call.sessionId(), call.childTurnId(), "agent:" + agentType, "The caller stopped waiting");
        ObjectNode body = Json.object().put("error", "No answer from " + call.agentType() + " in time")
                .put("failureKind", "TIMEOUT");
        PayloadRef ref = PayloadRef.of(body);
        List<SessionEvent> events = new ArrayList<>();
        events.add(new ToolCallFinished(t.turnId(), item.toolCallId(), c.callId(), item.tool(), ref.id(), ref.hash(),
                true, now()));
        AgentDefinition def = svc.agents.get(agentType, t.agentVersion()).orElse(null);
        if (def != null && def.agentCall(item.tool()).map(AgentCall::failTurn).orElse(false)) {
            events.add(failEvent(t, "TOOL_FAILURE", "Agent " + call.agentType() + " did not answer in time"));
        }
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), events, ns -> {
            publish("AgentCallFinished", Json.object().put("tool", item.tool()).put("status", "TIMEOUT")
                    .put("from", "agent:" + call.agentType()).put("to", "agent:" + agentType));
            afterTurnEnded(s, ns);
        });
        return Effect().none();
    }

    private Effect<SessionEvent, SessionState> onCancelTurn(SessionState s, CancelTurn c) {
        ActiveTurn t = s.turn();
        if (t == null || !t.turnId().equals(c.turnId())) return Effect().none();
        String reason = c.reason() == null ? "Cancelled by " + c.by() : c.reason();
        storeAndPersist(List.of(), List.of(new TurnCancelled(t.turnId(), c.by(), reason, t.inputTokens(),
                t.outputTokens(), t.cost(), now())), ns -> afterTurnEnded(s, ns));
        return Effect().none();
    }


    // ------------------------------------------------------------------------------------------------
    // Skills loaded on demand
    // ------------------------------------------------------------------------------------------------

    static final String USE_SKILL = "use_skill";
    static final String READ_RESOURCE = "read_skill_resource";

    /** Skills the model loaded with use_skill in this session, from the history. */
    private List<Skill> loadedSkills(SessionState s, AgentDefinition def) {
        List<Skill> out = new ArrayList<>();
        for (HistoryItem h : s.history()) {
            if (h.kind() != ItemKind.TOOL || !USE_SKILL.equals(h.toolName())) continue;
            JsonNode body = cache.get(h.ref());
            String id = body == null ? null : body.path("loaded").asText(null);
            if (id == null || out.stream().anyMatch(k -> k.id().equals(id))) continue;
            def.resolvedSkills().stream().filter(r -> r.id().equals(id)).findFirst()
                    .flatMap(r -> svc.skills.skill(r.id(), r.version())).ifPresent(out::add);
        }
        return out;
    }

    private boolean hasResources(AgentDefinition def, List<Skill> loaded) {
        for (ResolvedSkill r : def.resolvedSkills()) {
            if (r.loading() == Skill.Loading.ALWAYS
                    && svc.skills.skill(r.id(), r.version()).map(k -> !k.resources().isEmpty()).orElse(false)) {
                return true;
            }
        }
        return loaded.stream().anyMatch(k -> !k.resources().isEmpty());
    }

    /** The grant for a tool: the agent's own, or that of a skill the model loaded. */
    private ToolGrant grantFor(SessionState s, AgentDefinition def, String tool) {
        ToolGrant g = def.grant(tool).orElse(null);
        if (g != null) return g;
        for (Skill sk : loadedSkills(s, def)) {
            for (ToolGrant sg : sk.tools()) if (sg.tool().equals(tool)) return sg;
        }
        return null;
    }

    private void handleSkillTool(SessionState s, ActiveTurn t, AgentDefinition def, ToolItem item) {
        JsonNode args = cache.get(item.argsRef());
        String id = args == null ? null : args.path("skill").asText(null);
        ResolvedSkill rs = def.resolvedSkills().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
        Skill skill = rs == null ? null : svc.skills.skill(rs.id(), rs.version()).orElse(null);
        if (skill == null) {
            toolResultNow(t, item, Json.object().put("error", "No skill " + id + " for this agent"), true);
            return;
        }
        if (READ_RESOURCE.equals(item.tool())) {
            String name = args.path("name").asText("");
            String text = skill.resources().get(name);
            toolResultNow(t, item, text == null
                    ? Json.object().put("error", "Skill " + id + " has no resource " + name + "; it has " + skill.resources().keySet())
                    : Json.object().put("skill", id).put("name", name).put("text", text), text == null);
            return;
        }
        ObjectNode settings = svc.skillSettings(def);
        StringBuilder text = new StringBuilder();
        for (InstructionSection sec : skill.instructions()) appendSection(text, sec, settings);
        ObjectNode body = Json.object().put("loaded", skill.id()).put("version", skill.version())
                .put("instructions", text.toString().trim());
        var tools = body.putArray("tools");
        for (ToolGrant g : skill.tools()) tools.add(g.tool());
        for (AgentCall c : skill.agentCalls()) tools.add(c.name());
        if (!skill.resources().isEmpty()) {
            var res = body.putArray("resources");
            skill.resources().keySet().forEach(res::add);
        }
        PayloadRef ref = PayloadRef.of(body);
        storeAndPersist(List.of(ref.payload(t.subjectId(), body)), List.of(new ToolCallFinished(t.turnId(),
                item.toolCallId(), null, item.tool(), ref.id(), ref.hash(), false, now())), ns -> {
            publish("SkillLoaded", Json.object().put("turnId", t.turnId()).put("skill", skill.id())
                    .put("version", skill.version()));
            HookContext hc = hookContext(def, t.turnId(), t.subjectId());
            for (AgentHook h : hooksFor(def, HookPoint.SKILL_LOADED)) {
                CompletableFuture.runAsync(() -> h.skillLoaded(hc, skill.id()));
            }
        });
    }

    // ------------------------------------------------------------------------------------------------
    // Hooks
    // ------------------------------------------------------------------------------------------------

    private record Applied(String hookId, String version, String decision, String text) {}

    /** The outcome of one point's hooks. */
    static final class HookChain {
        JsonNode subject;
        boolean replaced;
        HookDecision stop;
        String askRole;
        final StringBuilder context = new StringBuilder();
        final List<Applied> applied = new ArrayList<>();

        static HookChain failed(Throwable error) {
            HookChain c = new HookChain();
            c.stop = HookDecision.refuse("The hooks failed: " + error);
            return c;
        }
    }

    @FunctionalInterface
    private interface HookCall {
        java.util.concurrent.CompletionStage<HookDecision> call(AgentHook hook, JsonNode subject);
    }

    private List<AgentHook> hooksFor(AgentDefinition def, HookPoint point) {
        List<AgentHook> out = new ArrayList<>();
        // Hooks added while running (such as in the governance policy) are the most general, so they come first.
        for (AgentHook h : svc.overrides.hooks(agentType)) if (h.points().contains(point)) out.add(h);
        for (AgentHook h : def.hooks()) if (h.points().contains(point)) out.add(h);
        if (point.runsInnerFirst()) java.util.Collections.reverse(out);
        return out;
    }

    private HookContext hookContext(AgentDefinition def, String turnId, String subjectId) {
        return new HookContext(agentType, sessionId, turnId, def.version(), subjectId, svc.skillSettings(def),
                svc.expressions);
    }

    /**
     * Runs the hooks one after another, each seeing the value as the one before left it, off the entity's thread.
     * The entity holds other work until they are done, then runs {@code then} with the outcome.
     */
    private void withHooks(List<AgentHook> hooks, HookPoint point, JsonNode subject, HookCall call,
                           Consumer<HookChain> then) {
        HookChain start = new HookChain();
        start.subject = subject;
        CompletableFuture<HookChain> f = CompletableFuture.completedFuture(start);
        for (AgentHook h : hooks) {
            f = f.thenCompose(o -> {
                if (o.stop != null) return CompletableFuture.completedFuture(o);
                CompletableFuture<HookDecision> d;
                try {
                    d = call.call(h, o.subject).toCompletableFuture()
                            .orTimeout(h.timeout().toMillis(), TimeUnit.MILLISECONDS);
                } catch (RuntimeException e) {
                    d = CompletableFuture.failedFuture(e);
                }
                return d.handle((dec, err) -> {
                    takeDecision(o, h, point, dec, unwrap(err));
                    return o;
                });
            });
        }
        busy = "hook";
        ctx.pipeToSelf(f, (o, err) -> new HooksRan(o, unwrap(err), x -> then.accept((HookChain) x)));
    }

    private static void takeDecision(HookChain o, AgentHook h, HookPoint point, HookDecision d, Throwable err) {
        if (err != null) {
            String msg = "Hook " + h.id() + " failed: " + (err instanceof TimeoutException ? "timed out" : err.getMessage());
            if (h.failsClosed(point)) {
                o.stop = switch (point) {
                    case BEFORE_TOOL_CALL -> HookDecision.deny(msg);
                    case BEFORE_OUTPUT -> HookDecision.block(msg);
                    default -> HookDecision.refuse(msg);
                };
                o.applied.add(new Applied(h.id(), h.version(), "FAILED_CLOSED", msg));
            } else {
                o.applied.add(new Applied(h.id(), h.version(), "FAILED_OPEN", msg));
            }
            return;
        }
        if (d == null || d.proceeds()) return;
        boolean taken = switch (d.kind()) {
            case REPLACE -> {
                boolean ok = d.value() != null && (point == HookPoint.TURN_START || point == HookPoint.BEFORE_TOOL_CALL
                        || point == HookPoint.AFTER_TOOL_CALL);
                if (ok) {
                    o.subject = d.value();
                    o.replaced = true;
                }
                yield ok;
            }
            case ADD_CONTEXT -> {
                boolean ok = point == HookPoint.BEFORE_MODEL_CALL && d.text() != null;
                if (ok) o.context.append("\n\n").append(d.text());
                yield ok;
            }
            case ASK -> {
                boolean ok = point == HookPoint.BEFORE_TOOL_CALL;
                if (ok && o.askRole == null) o.askRole = d.role() == null ? "operator" : d.role();
                yield ok;
            }
            case REFUSE -> {
                boolean ok = point == HookPoint.TURN_START || point == HookPoint.BEFORE_MODEL_CALL
                        || point == HookPoint.AFTER_MODEL_CALL;
                if (ok) o.stop = d;
                yield ok;
            }
            case DENY -> {
                boolean ok = point == HookPoint.BEFORE_TOOL_CALL;
                if (ok) o.stop = d;
                yield ok;
            }
            case REJECT, BLOCK -> {
                boolean ok = point == HookPoint.BEFORE_OUTPUT;
                if (ok) o.stop = d;
                yield ok;
            }
            case PROCEED -> false;
        };
        o.applied.add(new Applied(h.id(), h.version(), taken ? d.kind().name() : "IGNORED_" + d.kind().name(), d.text()));
    }

    /** Queues a HookApplied event for every hook that did something; they are written with the step's events. */
    private void recordHooks(String turnId, HookPoint point, String toolCallId, HookChain o, JsonNode before,
                             JsonNode after) {
        if (o.applied.isEmpty()) return;
        String beforeRef = null;
        String afterRef = null;
        if (o.replaced && before != null && after != null) {
            PayloadRef b = PayloadRef.of(before);
            PayloadRef a = PayloadRef.of(after);
            beforeRef = b.id();
            afterRef = a.id();
            pendingHookPayloads.add(b.payload(null, before));
            pendingHookPayloads.add(a.payload(null, after));
        }
        for (Applied a : o.applied) {
            boolean change = "REPLACE".equals(a.decision());
            pendingHookEvents.add(new HookApplied(turnId, a.hookId(), a.version(), point.name(), a.decision(), a.text(),
                    toolCallId, change ? beforeRef : null, change ? afterRef : null, now()));
            publish("HookApplied", Json.object().put("turnId", turnId).put("hook", a.hookId())
                    .put("point", point.name()).put("decision", a.decision()));
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Ending a turn
    // ------------------------------------------------------------------------------------------------

    private void budgetExceeded(SessionState s, ActiveTurn t, String scope, String message) {
        storeAndPersist(List.of(), List.of(new BudgetExceeded(t.turnId(), scope, message, now()),
                failEvent(t, "BUDGET", message)), ns -> {
            svc.controlEvent("agent:" + agentType + "/" + sessionId, "BudgetExceeded", scope + ": " + message);
            afterTurnEnded(s, ns);
        });
    }

    private TurnFailed failEvent(ActiveTurn t, String kind, String message) {
        return new TurnFailed(t.turnId(), kind, message, t.inputTokens(), t.outputTokens(), t.cost(), now());
    }

    /** Delivers the result of a turn that has just ended. Does nothing if the turn is still open. */
    private void afterTurnEnded(SessionState before, SessionState after) {
        if (before.turn() == null || after.turn() != null) return;
        TurnRecord rec = after.recentTurn(before.turn().turnId());
        if (rec == null) return;
        JsonNode output = rec.outputRef() == null ? null : cache.get(rec.outputRef());
        String kind = rec.completed() ? "TurnCompleted" : rec.cancelled() ? "TurnCancelled"
                : rec.handedOffTo() != null ? "TurnEnded" : "TurnFailed";
        publish(kind, Json.object().put("turnId", rec.turnId())
                .put("failureKind", rec.failureKind()).put("inputTokens", rec.inputTokens())
                .put("outputTokens", rec.outputTokens()).put("cost", rec.cost().toPlainString())
                .put("delegatedCost", rec.delegatedCost().toPlainString()));
        for (ToolItem item : before.turn().tools()) {
            if (item.taskId() != null && (item.status() == ToolStatus.AWAITING_APPROVAL
                    || item.status() == ToolStatus.OUTCOME_UNKNOWN)) {
                svc.closeTask(item.taskId(), "system:turn-ended");
            }
            if (item.status() == ToolStatus.RUNNING && item.isAgentCall()) {
                timers.cancel("agentcall-" + item.toolCallId());
                svc.cancelTurn(item.call().agentType(), item.call().sessionId(), item.call().childTurnId(),
                        "agent:" + agentType, "The calling turn ended");
            }
        }
        if (rec.handedOffTo() != null) return; // the agent that took the conversation answers
        TurnResult result = deliver(rec, output, rec.replyTo());
        AgentDefinition def = rec.agentVersion() == null ? null : svc.agents.get(agentType, rec.agentVersion()).orElse(null);
        if (def != null) {
            HookContext hc = hookContext(def, rec.turnId(), before.turn().subjectId());
            for (AgentHook h : hooksFor(def, HookPoint.TURN_END)) {
                CompletableFuture.runAsync(() -> h.turnEnd(hc, result));
            }
        }
    }

    private TurnResult deliver(TurnRecord rec, JsonNode output, ReplyTarget target) {
        TurnResult.Status status = rec.completed() ? TurnResult.Status.COMPLETED
                : rec.cancelled() ? TurnResult.Status.CANCELLED : TurnResult.Status.FAILED;
        TurnResult result = new TurnResult(agentType, sessionId, rec.turnId(), status, output, rec.failureKind(),
                rec.message(), rec.inputTokens(), rec.outputTokens(), rec.cost(), rec.agentVersion(), rec.model(),
                rec.delegatedCost());
        deliverResult(result, target);
        svc.listener.onTurnFinished(result);
        return result;
    }

    private void deliverResult(TurnResult result, ReplyTarget target) {
        if (target instanceof ReplyTarget.ToActor a) {
            a.ref().tell(new AgentReply.Finished(result));
        } else if (target instanceof ReplyTarget.ToWorkflow w) {
            svc.deliverToWorkflow(w.instanceId(), w.stepKey(), w.attempt(), result);
        } else if (target instanceof ReplyTarget.ToSession to) {
            svc.deliverToSession(to, result);
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Store payloads, then persist events, then act
    // ------------------------------------------------------------------------------------------------

    private void storeAndPersist(List<Payload> payloads, List<SessionEvent> events, Consumer<SessionState> after) {
        if (!pendingHookEvents.isEmpty() || !pendingHookPayloads.isEmpty()) {
            List<Payload> p = new ArrayList<>(pendingHookPayloads);
            p.addAll(payloads);
            List<SessionEvent> e = new ArrayList<>(pendingHookEvents);
            e.addAll(events);
            payloads = p;
            events = e;
            pendingHookPayloads.clear();
            pendingHookEvents.clear();
        }
        busy = "store";
        for (Payload p : payloads) cache.put(p.id(), p.body());
        pipeStore(payloads, events, after, 1);
    }

    private void pipeStore(List<Payload> payloads, List<SessionEvent> events, Consumer<SessionState> after, int attempt) {
        if (payloads.isEmpty()) {
            ctx.getSelf().tell(new Stored(payloads, events, after, null, attempt));
            return;
        }
        ctx.pipeToSelf(svc.payloads.putAll(payloads), (ok, err) -> new Stored(payloads, events, after, unwrap(err), attempt));
    }

    private Effect<SessionEvent, SessionState> onStored(SessionState s, Stored c) {
        if (c.error() != null) {
            if (c.attempt() >= 5) {
                throw new IllegalStateException("Payload store failed " + c.attempt() + " times", c.error());
            }
            ctx.getLog().warn("Session {} could not write payloads (attempt {}): {}", entityId, c.attempt(),
                    c.error().toString());
            timers.startSingleTimer("store-again", new StoreAgain(c.payloads(), c.events(), c.after(), c.attempt() + 1),
                    Duration.ofMillis(250L * c.attempt()));
            return Effect().none();
        }
        return persistNow(c.events(), c.after()).thenUnstashAll();
    }

    private org.apache.pekko.persistence.typed.javadsl.EffectBuilder<SessionEvent, SessionState> persistNow(
            List<SessionEvent> events, Consumer<SessionState> after) {
        return Effect().persist(events).thenRun(ns -> {
            busy = null;
            after.accept(ns);
            drive(ns);
        });
    }

    // ------------------------------------------------------------------------------------------------
    // Building model requests from history
    // ------------------------------------------------------------------------------------------------

    private ModelRequest buildRequest(SessionState s, AgentDefinition def, PromptTemplate prompt, String model) {
        ObjectNode settings = svc.skillSettings(def);
        StringBuilder system = new StringBuilder(prompt.text());
        for (InstructionSection sec : def.sections()) appendSection(system, sec, settings);
        List<Skill> loaded = loadedSkills(s, def);
        for (Skill sk : loaded) for (InstructionSection sec : sk.instructions()) appendSection(system, sec, settings);
        List<ResolvedSkill> offered = def.resolvedSkills().stream()
                .filter(r -> r.loading() == Skill.Loading.ON_DEMAND && loaded.stream().noneMatch(l -> l.id().equals(r.id())))
                .toList();
        if (!offered.isEmpty()) {
            system.append("\n\nSkills you can load with the use_skill tool when a case needs them:");
            for (ResolvedSkill r : offered) system.append("\n- ").append(r.id()).append(": ").append(r.description());
        }
        if (def.outputSchema() != null) {
            system.append("\n\nWhen you give your final answer, reply with only a JSON document that matches this JSON Schema:\n")
                    .append(Json.write(def.outputSchema()));
        }
        List<HistoryItem> items = s.history();
        for (HistoryItem h : items) {
            if (h.kind() == ItemKind.SUMMARY) {
                JsonNode body = cache.get(h.ref());
                if (body != null) system.append("\n\nSummary of the conversation so far:\n").append(body.path("summary").asText());
            }
        }
        int max = def.memory().maxMessages();
        if (max > 0 && items.size() > max) {
            int start = items.size() - max;
            while (start > 0 && items.get(start).kind() != ItemKind.USER) start--;
            items = items.subList(start, items.size());
        }
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatMessage.system(system.toString()));
        msgs.addAll(toMessages(items));
        List<ToolSpec> specs = new ArrayList<>();
        for (ToolGrant g : def.tools()) {
            if (svc.toolOff(agentType, g.tool())) continue;
            svc.tools.get(g.tool()).ifPresent(tool -> specs.add(tool.descriptor().toSpec()));
        }
        for (Skill sk : loaded) {
            for (ToolGrant g : sk.tools()) {
                if (def.grant(g.tool()).isEmpty() && !svc.toolOff(agentType, g.tool())) {
                    svc.tools.get(g.tool()).ifPresent(tool -> specs.add(tool.descriptor().toSpec()));
                }
            }
            for (AgentCall call : sk.agentCalls()) specs.add(agentToolSpec(call));
        }
        for (AgentCall call : def.agentCalls()) specs.add(agentToolSpec(call));
        if (!offered.isEmpty()) {
            ObjectNode schema = Json.object().put("type", "object");
            var en = schema.putObject("properties").putObject("skill").put("type", "string").putArray("enum");
            for (ResolvedSkill r : offered) en.add(r.id());
            schema.putArray("required").add("skill");
            specs.add(new ToolSpec(USE_SKILL, "Loads a skill: its instructions and tools join this conversation.", schema));
        }
        if (hasResources(def, loaded)) {
            ObjectNode schema = Json.object().put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("skill").put("type", "string");
            props.putObject("name").put("type", "string");
            schema.putArray("required").add("skill").add("name");
            specs.add(new ToolSpec(READ_RESOURCE, "Reads a reference text of one of your skills.", schema));
        }
        return new ModelRequest(model, sanitize(msgs), specs, def.outputSchema(), 0);
    }

    private static void appendSection(StringBuilder system, InstructionSection sec, ObjectNode settings) {
        JsonNode values = sec.skillId() != null && settings.path("skills").has(sec.skillId())
                ? settings.path("skills").get(sec.skillId()) : settings;
        system.append("\n\n");
        if (sec.title() != null && !sec.title().isBlank()) system.append("## ").append(sec.title()).append("\n");
        system.append(Json.renderSettings(sec.text(), values));
    }

    private List<ChatMessage> toMessages(List<HistoryItem> items) {
        List<ChatMessage> msgs = new ArrayList<>();
        for (HistoryItem h : items) {
            JsonNode body = cache.get(h.ref());
            if (body == null) continue; // erased
            switch (h.kind()) {
                case USER -> {
                    JsonNode in = body.path("input");
                    msgs.add(ChatMessage.user(in.isTextual() ? in.asText() : Json.write(in)));
                }
                case FEEDBACK -> msgs.add(ChatMessage.user(body.path("text").asText()));
                case ASSISTANT -> {
                    ModelResponse r = Json.fromJson(body, ModelResponse.class);
                    msgs.add(ChatMessage.assistant(r.text(), r.toolCalls()));
                }
                case TOOL -> msgs.add(ChatMessage.toolResult(h.toolCallId(), h.toolName(),
                        body.isTextual() ? body.asText() : Json.write(body)));
                case AGENT_RESULT -> msgs.add(ChatMessage.user("The answer of agent " + h.toolName()
                        + " (call " + h.toolCallId() + ") has arrived: " + (body.isTextual() ? body.asText() : Json.write(body))));
                case SUMMARY -> { }
            }
        }
        return msgs;
    }

    /**
     * Makes the conversation well formed for providers that require every tool call to have a result:
     * a tool call left without one (a failed turn) gets a result saying it was not run.
     */
    private static List<ChatMessage> sanitize(List<ChatMessage> msgs) {
        List<ChatMessage> out = new ArrayList<>();
        for (int i = 0; i < msgs.size(); i++) {
            ChatMessage m = msgs.get(i);
            out.add(m);
            if (!m.toolCalls().isEmpty()) {
                // Results go in the order of the calls, whatever order they finished in.
                Map<String, ChatMessage> answered = new HashMap<>();
                int j = i + 1;
                while (j < msgs.size() && msgs.get(j).role() == com.provenmap.durableagents.model.Role.TOOL) {
                    answered.put(msgs.get(j).toolCallId(), msgs.get(j));
                    j++;
                }
                for (ToolCallRequest tc : m.toolCalls()) {
                    ChatMessage r = answered.get(tc.id());
                    out.add(r != null ? r : ChatMessage.toolResult(tc.id(), tc.name(), "{\"error\":\"not run\"}"));
                }
                i = j - 1;
            }
        }
        return out;
    }

    /**
     * The largest reply a budgeted call asks for, and so reserves from the daily budget. A per-call token budget
     * lowers it. Calls of agents with no budget set no limit, so the gateway's default applies.
     */
    static final long MAX_REPLY_TOKENS = 4096;
    /** A call that cannot get at least this much room for its reply is refused as over budget. */
    static final long MIN_REPLY_TOKENS = 32;

    /** How many reply tokens {@code spendLeft} pays for; unlimited when output is free. */
    private static long replyRoom(BigDecimal spendLeft, BigDecimal outPerToken) {
        if (spendLeft.signum() < 0) return -1;
        if (outPerToken.signum() <= 0) return Long.MAX_VALUE;
        return spendLeft.divide(outPerToken, 0, java.math.RoundingMode.FLOOR).longValue();
    }

    private static long estimateTokens(ModelRequest r) {
        long chars = 0;
        for (ChatMessage m : r.messages()) {
            chars += m.content() == null ? 0 : m.content().length();
            for (ToolCallRequest tc : m.toolCalls()) chars += tc.arguments() == null ? 0 : tc.arguments().toString().length();
        }
        for (ToolSpec t : r.tools()) chars += t.description().length() + t.inputSchema().toString().length();
        return chars / 4 + 16;
    }

    // ------------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------------

    private void armRetry(Instant at) {
        long ms = Math.max(10, Duration.between(now(), at).toMillis());
        timers.startSingleTimer("retry", new RetryTick(), Duration.ofMillis(ms));
    }

    private void publish(String kind, ObjectNode data) {
        data.put("agentType", agentType).put("sessionId", sessionId);
        svc.activity.publish("session", entityId, kind, data);
    }

    private static String turnIdOf(SessionState s) {
        return s.turn() == null ? null : s.turn().turnId();
    }

    private Instant now() {
        return svc.clock.instant();
    }

    private static Throwable unwrap(Throwable t) {
        while (t instanceof CompletionException && t.getCause() != null) t = t.getCause();
        return t;
    }

    private SessionView view(SessionState s) {
        List<PendingDecision> pending = new ArrayList<>();
        if (s.turn() != null) {
            for (ToolItem i : s.turn().tools()) {
                if (i.status() == ToolStatus.AWAITING_APPROVAL || i.status() == ToolStatus.OUTCOME_UNKNOWN) {
                    pending.add(new PendingDecision(i.toolCallId(), i.tool(), i.taskId(), i.status().name()));
                }
            }
        }
        List<TurnSummary> turns = new ArrayList<>();
        for (TurnRecord r : s.recentTurns()) {
            turns.add(new TurnSummary(r.turnId(), r.completed() ? "COMPLETED" : r.cancelled() ? "CANCELLED"
                    : r.handedOffTo() != null ? "HANDED_OFF" : "FAILED", r.failureKind(),
                    r.inputTokens(), r.outputTokens(), r.cost(), r.agentVersion(), r.model(), r.at()));
        }
        return new SessionView(agentType, sessionId, turnIdOf(s), s.turn() == null ? "IDLE" : s.turn().phase().name(),
                s.history().size(), s.inputTokens(), s.outputTokens(), s.cost(), s.paused(), pending, turns);
    }

    /** Envelope helper for callers outside sharding. */
    public static ShardingEnvelope<SessionCommand> envelope(String agentType, String sessionId, SessionCommand c) {
        return new ShardingEnvelope<>(entityId(agentType, sessionId), c);
    }

    static String newTurnId() {
        return UUID.randomUUID().toString();
    }
}
