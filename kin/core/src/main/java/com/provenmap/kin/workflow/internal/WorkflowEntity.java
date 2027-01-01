package com.provenmap.kin.workflow.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.agent.Overrides;
import com.provenmap.kin.agent.ReplyTarget;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.inbox.HumanTask;
import com.provenmap.kin.internal.Services;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.json.SchemaValidator;
import com.provenmap.kin.payload.PayloadRef;
import com.provenmap.kin.payload.PayloadStore.Payload;
import com.provenmap.kin.tool.Tool;
import com.provenmap.kin.tool.ToolException;
import com.provenmap.kin.tool.ToolInvocation;
import com.provenmap.kin.workflow.ExternalTask;
import com.provenmap.kin.workflow.ExternalTaskHandler;
import com.provenmap.kin.workflow.GraphSpec;
import com.provenmap.kin.workflow.NodeSpec;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import com.provenmap.kin.workflow.internal.WorkflowCommand.*;
import com.provenmap.kin.workflow.internal.WorkflowEvent.*;
import com.provenmap.kin.workflow.internal.WorkflowState.*;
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
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.RecoveryCompleted;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.Effect;
import org.apache.pekko.persistence.typed.javadsl.EffectBuilder;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;
import org.apache.pekko.persistence.typed.javadsl.SignalHandler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * One workflow instance: an event-sourced entity that runs a graph spec step by step.
 *
 * <p>Like the agent session, it decides the next step from its state, stores payloads, persists the step's start,
 * and only then acts; each result is persisted before the next step runs. After a crash, {@link #drive} resumes at
 * the last finished step: steps that started and did not finish are sent again where that is safe (agent turns,
 * human tasks, timers, event waits, subflows and external tasks are all idempotent by step), and a non-idempotent
 * tool call goes to a person.
 */
public final class WorkflowEntity extends EventSourcedBehavior<WorkflowCommand, WorkflowEvent, WorkflowState> {

    public static final EntityTypeKey<WorkflowCommand> TYPE_KEY = EntityTypeKey.create(WorkflowCommand.class, "kin-workflow");

    public static String taskId(String instanceId, String stepKey) {
        return com.provenmap.kin.inbox.TaskIds.workflow(instanceId, stepKey);
    }

    public static Behavior<WorkflowCommand> create(EntityContext<WorkflowCommand> ec, Services services) {
        return Behaviors.setup(ctx -> Behaviors.withTimers(timers ->
                new WorkflowEntity(ctx, timers, ec.getShard(), ec.getEntityId(), services)));
    }

    private final ActorContext<WorkflowCommand> ctx;
    private final TimerScheduler<WorkflowCommand> timers;
    private final ActorRef<ClusterSharding.ShardCommand> shard;
    private final String instanceId;
    private final Services svc;

    private GraphSpec spec;
    private final Map<String, JsonNode> cache = new HashMap<>();
    private final Set<String> issued = new HashSet<>();
    /** Steps whose wait for a free participant has been shown as activity. */
    private final Set<String> waitingNoted = new HashSet<>();
    private final Map<String, Span> spans = new HashMap<>();
    private final Map<String, Long> spanStarts = new HashMap<>();
    private boolean ready = false;
    private boolean parentNotified = false;
    private String busy = null;

    private WorkflowEntity(ActorContext<WorkflowCommand> ctx, TimerScheduler<WorkflowCommand> timers,
                           ActorRef<ClusterSharding.ShardCommand> shard, String instanceId, Services services) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + instanceId),
                SupervisorStrategy.restartWithBackoff(Duration.ofMillis(200), Duration.ofSeconds(5), 0.2));
        this.ctx = ctx;
        this.timers = timers;
        this.shard = shard;
        this.instanceId = instanceId;
        this.svc = services;
    }

    @Override
    public WorkflowState emptyState() {
        return WorkflowState.empty(instanceId);
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(100, 2);
    }

    @Override
    public EventHandler<WorkflowState, WorkflowEvent> eventHandler() {
        return newEventHandlerBuilder().forAnyState().onAnyEvent(WorkflowState::apply);
    }

    @Override
    public SignalHandler<WorkflowState> signalHandler() {
        return newSignalHandlerBuilder()
                .onSignal(RecoveryCompleted.instance(), this::onRecovered)
                .onSignal(PostStop.instance(), s -> svc.activity.publish("workflow", instanceId, "EntityStopped", null))
                .build();
    }

    @Override
    public CommandHandler<WorkflowCommand, WorkflowEvent, WorkflowState> commandHandler() {
        return newCommandHandlerBuilder().forAnyState().onAnyCommand(this::onCommand);
    }

    private Effect<WorkflowEvent, WorkflowState> onCommand(WorkflowState s, WorkflowCommand cmd) {
        return switch (cmd) {
            case Start c -> onStart(s, c);
            case GetStatus c -> {
                c.replyTo().tell(s.toStatus());
                yield Effect().none();
            }
            case GetResult c -> {
                if (!ready && s.status() != WorkflowStatus.Status.NOT_STARTED) yield Effect().stash();
                c.replyTo().tell(new ResultReply(s.toStatus(), s.resultRef() == null ? null : cache.get(s.resultRef()),
                        s.stateRef() == null ? null : cache.get(s.stateRef())));
                yield Effect().none();
            }
            case GetSpec c -> {
                if (!ready && s.status() != WorkflowStatus.Status.NOT_STARTED) yield Effect().stash();
                c.replyTo().tell(new SpecJson(spec == null ? null : com.provenmap.kin.workflow.GraphSpecs.toJson(spec)));
                yield Effect().none();
            }
            case SimulateCrash c -> {
                if (svc.allowSimulatedCrash) throw new IllegalStateException("Simulated crash of workflow " + instanceId);
                yield Effect().none();
            }
            case Loaded c -> onLoaded(s, c);
            case StartSpecLoaded c -> onStartSpecLoaded(s, c);
            case Stored c -> onStored(s, c);
            case StoreAgain c -> {
                pipeStore(c.payloads(), c.events(), c.after(), c.attempt());
                yield Effect().none();
            }
            case RetryTick c -> {
                drive(s);
                yield Effect().none();
            }
            case Idle c -> {
                if (s.finished() && busy == null) shard.tell(new ClusterSharding.Passivate<>(ctx.getSelf()));
                yield Effect().none();
            }
            default -> {
                if (!ready || busy != null) yield Effect().stash();
                yield onStepCommand(s, cmd);
            }
        };
    }

    private Effect<WorkflowEvent, WorkflowState> onStepCommand(WorkflowState s, WorkflowCommand cmd) {
        return switch (cmd) {
            case AgentStepFinished c -> {
                Token t = s.token(c.stepKey());
                if (t == null || t.status() != TokenStatus.STARTED || t.attempt() != c.attempt()) yield Effect().none();
                NodeSpec node = node(t.nodeId());
                TurnResult r = c.result();
                if ("plan".equals(node.type())) {
                    onPlanWritten(s, t, node, r);
                    yield Effect().none();
                }
                if ("task".equals(node.type())) {
                    if (t.assignee() == null || !t.assignee().startsWith("agent:")) yield Effect().none();
                    if (r.completed()) finishStep(s, t, node, agentDecision(t.assignee(), r.output()));
                    else failStep(s, t, node, "AGENT_" + r.failureKind(), r.message(),
                            Set.of("MODEL_FAILURE", "BUSY", "INVALID_OUTPUT").contains(r.failureKind()));
                    yield Effect().none();
                }
                if (!"agent".equals(node.type())) yield Effect().none();
                if (r.completed()) {
                    finishStep(s, t, node, r.output());
                } else {
                    boolean retryable = Set.of("MODEL_FAILURE", "BUSY", "INVALID_OUTPUT").contains(r.failureKind());
                    failStep(s, t, node, "AGENT_" + r.failureKind(), r.message(), retryable);
                }
                yield Effect().none();
            }
            case ToolReplied c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "tool");
                if (t == null) yield Effect().none();
                NodeSpec node = node(t.nodeId());
                Throwable err = c.error();
                if (err == null) {
                    finishStep(s, t, node, c.result() == null ? Json.object() : c.result());
                } else if (err instanceof ToolException te && te.kind() == ToolException.Kind.REJECTED) {
                    failStep(s, t, node, "TOOL_REJECTED", te.getMessage(), false);
                } else if (err instanceof TimeoutException && !isIdempotent(node)) {
                    outcomeUnknown(s, t, node, "The tool call timed out");
                } else {
                    boolean retryable = err instanceof TimeoutException
                            || (err instanceof ToolException te2 && te2.kind() == ToolException.Kind.TRANSIENT);
                    failStep(s, t, node, err instanceof TimeoutException ? "TIMEOUT" : "TOOL_FAILURE",
                            String.valueOf(err.getMessage()), retryable);
                }
                yield Effect().none();
            }
            case CompleteTask c -> {
                Token t = s.token(c.stepKey());
                if (t == null) {
                    c.replyTo().tell(new Ack(false, "No open task for step " + c.stepKey()));
                    yield Effect().none();
                }
                NodeSpec node = node(t.nodeId());
                Decision d = c.decision();
                String by = d.decidedBy() == null ? "unknown" : d.decidedBy();
                if (t.status() == TokenStatus.STARTED && ("human".equals(node.type())
                        || ("task".equals(node.type()) && (t.assignee() == null || !t.assignee().startsWith("agent:"))))) {
                    if (!Set.of(Decision.Kind.COMPLETE, Decision.Kind.APPROVE, Decision.Kind.REJECT).contains(d.kind())) {
                        c.replyTo().tell(new Ack(false, "A human task takes COMPLETE, APPROVE or REJECT"));
                        yield Effect().none();
                    }
                    ObjectNode result = Json.object().put("decision", d.kind().name()).put("by", by);
                    if (d.note() != null) result.put("note", d.note());
                    result.set("data", d.data() == null ? Json.object() : d.data());
                    String taskId = t.taskId();
                    finishStep(s, t, node, result, ns -> {
                        svc.closeTask(taskId, by);
                        c.replyTo().tell(new Ack(true, null));
                    });
                } else if (t.status() == TokenStatus.STARTED && "plan".equals(node.type()) && "APPROVING".equals(t.phase())) {
                    onPlanDecision(s, t, node, d, by, c.replyTo());
                } else if (t.status() == TokenStatus.OUTCOME_UNKNOWN) {
                    String taskId = t.taskId();
                    Instant at = now();
                    switch (d.kind()) {
                        case MARK_DONE -> finishStep(s, t, node, d.data() == null ? Json.object().put("status", "done") : d.data(),
                                List.of(new StepOutcomeResolved(t.stepKey(), d.kind(), by, at)), ns -> {
                                    svc.closeTask(taskId, by);
                                    c.replyTo().tell(new Ack(true, null));
                                });
                        case RETRY -> storeAndPersist(List.of(), List.of(new StepOutcomeResolved(t.stepKey(), d.kind(), by, at)),
                                ns -> {
                                    svc.closeTask(taskId, by);
                                    c.replyTo().tell(new Ack(true, null));
                                });
                        case FAIL -> failStep(s, t, node, "OUTCOME_UNKNOWN", "Marked as failed by " + by, false,
                                List.of(new StepOutcomeResolved(t.stepKey(), d.kind(), by, at)), ns -> {
                                    svc.closeTask(taskId, by);
                                    c.replyTo().tell(new Ack(true, null));
                                });
                        default -> c.replyTo().tell(new Ack(false, "Expected MARK_DONE, RETRY or FAIL"));
                    }
                } else {
                    c.replyTo().tell(new Ack(false, "Step " + c.stepKey() + " is not waiting for a person"));
                }
                yield Effect().none();
            }
            case DeclineTask c -> {
                Token t = s.token(c.stepKey());
                if (t == null || t.status() != TokenStatus.STARTED || !"task".equals(node(t.nodeId()).type())) {
                    c.replyTo().tell(new Ack(false, "No task node is waiting at step " + c.stepKey()));
                    yield Effect().none();
                }
                if (!holds(t.assignee(), c.by())) {
                    c.replyTo().tell(new Ack(false, c.by() + " does not hold this task"));
                    yield Effect().none();
                }
                NodeSpec node = node(t.nodeId());
                String who = t.assignee();
                storeAndPersist(List.of(), List.of(new TaskDeclined(t.stepKey(), who, c.reason(), now())), ns -> {
                    c.replyTo().tell(new Ack(true, null));
                    publish("TaskDeclined", Json.object().put("stepKey", t.stepKey()).put("participant", who)
                            .put("reason", c.reason()));
                    assignTask(ns, ns.token(t.stepKey()), node);
                });
                yield Effect().none();
            }
            case RobotTaskFinished c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "task");
                String who = "robot:" + c.robotId();
                if (t == null || !who.equals(t.assignee())) yield Effect().none();
                NodeSpec node = node(t.nodeId());
                if (c.error() == null) {
                    ObjectNode result = Json.object().put("decision", "COMPLETE").put("by", who);
                    result.set("data", c.result() == null ? Json.object() : c.result());
                    if (c.milestones() != null && !c.milestones().isEmpty()) result.set("milestones", c.milestones());
                    finishStep(s, t, node, result);
                    yield Effect().none();
                }
                // The robot cannot finish: never offer it this task again, cancel what it holds, then retry or fail.
                String kind = c.fault() ? "ROBOT_FAULT" : c.error().startsWith("ROBOT_OFFLINE") ? "ROBOT_OFFLINE"
                        : c.error().startsWith("ROBOT_BUSY") || c.error().startsWith("ROBOT_CANNOT_TAKE")
                        || c.error().startsWith("ROBOT_RETIRED") ? "ROBOT_UNAVAILABLE"
                        : "ROBOT_FAILED";
                boolean retryable = !"ROBOT_FAILED".equals(kind);
                String taskId = t.taskId();
                svc.cancelRobotTask(c.robotId(), taskId);
                failStep(s, t, node, kind, c.error(), retryable,
                        List.of(new TaskDeclined(t.stepKey(), who, kind, now())), ns -> {});
                yield Effect().none();
            }
            case ReplanReady c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "plan");
                if (t == null || !"RUNNING".equals(t.phase()) || t.planVersion() != c.planVersion()) yield Effect().none();
                NodeSpec node = node(t.nodeId());
                planFeedback.put(t.stepKey(), c.feedback());
                storeAndPersist(List.of(), List.of(new PlanFailed(t.stepKey(), t.planVersion(), c.failure(), now())), ns -> {
                    publish("PlanFailed", Json.object().put("stepKey", t.stepKey()).put("version", t.planVersion())
                            .put("failure", c.failure()));
                    issuePlan(ns, ns.token(t.stepKey()), node);
                });
                yield Effect().none();
            }
            case AssignmentChosen c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "task");
                if (t == null || t.assignee() != null) yield Effect().none();
                NodeSpec node = node(t.nodeId());
                if (c.error() != null) {
                    ctx.getLog().warn("Workflow {}: assignment for step {} failed, retrying: {}", instanceId, c.stepKey(),
                            c.error().toString());
                    issued.remove(t.stepKey() + "#" + t.attempt());
                    armRetry(now().plusSeconds(1));
                    yield Effect().none();
                }
                if (c.participant() == null && Boolean.TRUE.equals(node.assignTo().waitForFree())) {
                    // No one can take it now: ask again later, until the step's timeout. Nothing is recorded.
                    if (waitingNoted.add(t.stepKey() + "#" + t.attempt())) {
                        publish("TaskWaiting", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id())
                                .put("reason", c.reason()));
                    }
                    issued.remove(t.stepKey() + "#" + t.attempt());
                    armRetry(now().plus(svc.taskWaitInterval));
                    yield Effect().none();
                }
                String who = c.participant() != null ? c.participant() : "role|" + fallbackRole(t, node);
                storeAndPersist(List.of(), List.of(new TaskAssigned(t.stepKey(), who, c.reason(), now())), ns -> {
                    publish("TaskAssigned", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id())
                            .put("participant", who).put("reason", c.reason())
                            .put("from", "workflow:" + s.workflowId())
                            .put("to", who == null ? null : who.startsWith("role|") ? "role:" + who.substring(5) : who));
                    offer(ns, ns.token(t.stepKey()), node);
                });
                yield Effect().none();
            }
            case ExternalTaskFinished c -> {
                Token t = s.token(c.stepKey());
                if (t == null || t.status() != TokenStatus.STARTED || !"external".equals(node(t.nodeId()).type())) {
                    c.replyTo().tell(new Ack(false, "No external task is running for step " + c.stepKey()));
                    yield Effect().none();
                }
                NodeSpec node = node(t.nodeId());
                if (c.error() == null) {
                    finishStep(s, t, node, c.result() == null ? Json.object() : c.result(),
                            ns -> c.replyTo().tell(new Ack(true, null)));
                } else {
                    failStep(s, t, node, "EXTERNAL_FAILURE", c.error(), true, List.of(),
                            ns -> c.replyTo().tell(new Ack(true, null)));
                }
                yield Effect().none();
            }
            case EventArrived c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "event");
                if (t != null) finishStep(s, t, node(t.nodeId()), c.payload() == null ? Json.object() : c.payload());
                yield Effect().none();
            }
            case SubflowFinished c -> {
                Token pt = started(s, c.stepKey(), c.attempt(), "plan");
                if (pt != null) {
                    if ("RUNNING".equals(pt.phase()) && planChildId(pt).equals(c.result().instanceId())) {
                        onPlanFinished(s, pt, node(pt.nodeId()), c.result());
                    }
                    yield Effect().none();
                }
                Token t = started(s, c.stepKey(), c.attempt(), "subflow");
                if (t == null) yield Effect().none();
                NodeSpec node = node(t.nodeId());
                if (c.result().status() == WorkflowStatus.Status.COMPLETED) {
                    finishStep(s, t, node, c.result().result() == null ? Json.object() : c.result().result());
                } else {
                    failStep(s, t, node, "SUBFLOW_" + c.result().status(), c.result().failure(), false);
                }
                yield Effect().none();
            }
            case TimerFired c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "timer");
                if (t != null) finishStep(s, t, node(t.nodeId()), Json.object().put("firedAt", now().toString()));
                yield Effect().none();
            }
            case StepTimedOut c -> {
                Token t = s.token(c.stepKey());
                if (t == null || t.status() != TokenStatus.STARTED || t.attempt() != c.attempt()) yield Effect().none();
                NodeSpec node = node(t.nodeId());
                if ("task".equals(node.type()) && node.escalateTo() != null && !t.escalated()) {
                    Duration again = Duration.parse(node.timeout());
                    Instant deadline = now().plus(again);
                    String from = t.assignee();
                    storeAndPersist(List.of(), List.of(new HumanTaskEscalated(t.stepKey(), node.escalateTo(), deadline, now())),
                            ns -> {
                                publish("TaskEscalated", Json.object().put("stepKey", t.stepKey())
                                        .put("capability", node.escalateTo()).put("from", from));
                                timers.startSingleTimer("timeout-" + t.stepKey(), new StepTimedOut(t.stepKey(), t.attempt()), again);
                                assignTask(ns, ns.token(t.stepKey()), node);
                            });
                } else if ("human".equals(node.type()) && node.escalateTo() != null && !t.escalated()) {
                    Instant deadline = now().plus(Duration.parse(node.timeout()));
                    String taskId = t.taskId();
                    storeAndPersist(List.of(), List.of(new HumanTaskEscalated(t.stepKey(), node.escalateTo(), deadline, now())),
                            ns -> {
                                svc.escalateTask(taskId, node.escalateTo(), deadline);
                                publish("HumanTaskEscalated", Json.object().put("stepKey", t.stepKey())
                                        .put("role", node.escalateTo()));
                            });
                } else {
                    String taskId = t.taskId();
                    failStep(s, t, node, "TIMEOUT", "No result within " + node.timeout(),
                            Set.of("external", "event").contains(node.type()), List.of(), ns -> {
                                if (taskId != null && Set.of("human", "task").contains(node.type())) svc.closeTask(taskId, "system:timeout");
                                if ("plan".equals(node.type())) {
                                    if (taskId != null) svc.closeTask(taskId, "system:timeout");
                                    if ("RUNNING".equals(t.phase())) {
                                        svc.sharding().entityRefFor(TYPE_KEY, planChildId(t)).tell(new Cancel("system:timeout",
                                                "the plan node timed out", ctx.getSystem().ignoreRef()));
                                    }
                                }
                            });
                }
                yield Effect().none();
            }
            case DispatchFailed c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "external");
                if (t != null) failStep(s, t, node(t.nodeId()), "DISPATCH_FAILED", String.valueOf(c.error().getMessage()), true);
                yield Effect().none();
            }
            case CorrelationFailed c -> {
                Token t = started(s, c.stepKey(), c.attempt(), "event");
                if (t != null) failStep(s, t, node(t.nodeId()), "EXPRESSION", c.message(), false);
                yield Effect().none();
            }
            case Cancel c -> {
                if (!s.running()) {
                    c.replyTo().tell(new Ack(false, "The workflow is not running"));
                    yield Effect().none();
                }
                List<Token> open = new ArrayList<>(s.tokens());
                storeAndPersist(List.of(), List.of(new WorkflowCancelled(c.by(), c.reason(), now())), ns -> {
                    for (Token t : open) stopStepWork(t, c.by(), "the workflow was cancelled: " + c.reason());
                    c.replyTo().tell(new Ack(true, null));
                    onFinished(ns);
                });
                yield Effect().none();
            }
            case RetryStep c -> {
                Token t = s.token(c.stepKey());
                String refused = operable(s, t, c.stepKey());
                if (refused != null) {
                    c.replyTo().tell(new Ack(false, refused));
                    yield Effect().none();
                }
                NodeSpec node = node(t.nodeId());
                stopStepWork(t, c.by(), "retried by " + c.by() + ": " + c.reason());
                Instant at = now();
                storeAndPersist(List.of(), List.of(new StepFailed(t.stepKey(), node.id(), t.branch(), t.attempt(),
                        "OPERATOR_RETRY", "Retried by " + c.by() + ": " + c.reason(), true, at, null, false, at)), ns -> {
                    publish("StepRetried", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id())
                            .put("by", c.by()).put("reason", c.reason()));
                    c.replyTo().tell(new Ack(true, "Step " + t.stepKey() + " starts again as attempt " + (t.attempt() + 2)));
                });
                yield Effect().none();
            }
            case SkipStep c -> {
                Token t = s.token(c.stepKey());
                String refused = operable(s, t, c.stepKey());
                if (refused != null) {
                    c.replyTo().tell(new Ack(false, refused));
                    yield Effect().none();
                }
                NodeSpec node = node(t.nodeId());
                if (Set.of("decision", "parallel", "join", "end", "fail").contains(node.type())) {
                    c.replyTo().tell(new Ack(false, "A " + node.type() + " node can't be skipped"));
                    yield Effect().none();
                }
                stopStepWork(t, c.by(), "skipped by " + c.by() + ": " + c.reason());
                JsonNode output = c.output() == null ? Json.object() : c.output();
                finishStep(s, t, node, output, ns -> {
                    publish("StepSkipped", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id())
                            .put("by", c.by()).put("reason", c.reason()));
                    c.replyTo().tell(new Ack(true, "Step " + t.stepKey() + " finished with the given output"));
                });
                yield Effect().none();
            }
            default -> Effect().unhandled();
        };
    }

    /** Why an operator can't retry or skip this step now, or null when they can. */
    private static String operable(WorkflowState s, Token t, String stepKey) {
        if (!s.running()) return "The workflow is not running";
        if (t == null) return "No step " + stepKey + " is running or waiting in this workflow";
        if (t.status() != TokenStatus.STARTED && t.status() != TokenStatus.WAITING_RETRY
                && t.status() != TokenStatus.OUTCOME_UNKNOWN) {
            return "Step " + stepKey + " is " + t.status() + "; only running or waiting steps can be retried or skipped";
        }
        return null;
    }

    /**
     * Stops whatever a step started: cancels its agent turn, closes its task, takes back a robot's task, and
     * cancels a plan's or subflow's child instance. Late answers are ignored because the attempt no longer matches.
     */
    private void stopStepWork(Token t, String by, String reason) {
        timers.cancel("timeout-" + t.stepKey());
        if (t.status() != TokenStatus.STARTED && t.status() != TokenStatus.OUTCOME_UNKNOWN) return;
        NodeSpec node = node(t.nodeId());
        if (t.taskId() != null) svc.closeTask(t.taskId(), by);
        String turnId = instanceId + "/" + t.stepKey() + "/a" + t.attempt();
        switch (node.type()) {
            case "agent" -> {
                String sessionId = "step".equals(node.session()) ? instanceId + "/" + t.stepKey() : instanceId;
                svc.cancelTurn(node.agent(), sessionId, turnId, by, reason);
            }
            case "task" -> {
                if (t.assignee() == null || t.assignee().startsWith("role|")) break;
                com.provenmap.kin.participant.ParticipantId p = com.provenmap.kin.participant.ParticipantId.parse(t.assignee());
                if (p.kind() == com.provenmap.kin.participant.ParticipantId.Kind.AGENT) {
                    svc.cancelTurn(p.id(), instanceId + "/" + t.stepKey(), turnId, by, reason);
                } else if (p.kind() == com.provenmap.kin.participant.ParticipantId.Kind.ROBOT && t.taskId() != null) {
                    svc.cancelRobotTask(p.id(), t.taskId());
                }
            }
            case "plan" -> {
                if ("RUNNING".equals(t.phase())) {
                    svc.sharding().entityRefFor(TYPE_KEY, planChildId(t)).tell(new Cancel(by, reason, ctx.getSystem().ignoreRef()));
                }
            }
            case "subflow" -> svc.sharding().entityRefFor(TYPE_KEY, instanceId + "~" + t.stepKey())
                    .tell(new Cancel(by, reason, ctx.getSystem().ignoreRef()));
            default -> { }
        }
    }

    /** The token of a running step, if it matches; null for a stale or repeated message. */
    private Token started(WorkflowState s, String stepKey, int attempt, String type) {
        Token t = s.token(stepKey);
        if (t == null || t.status() != TokenStatus.STARTED || t.attempt() != attempt) return null;
        NodeSpec node = node(t.nodeId());
        return type.equals(node.type()) ? t : null;
    }

    // ------------------------------------------------------------------------------------------------
    // Starting and recovering
    // ------------------------------------------------------------------------------------------------

    private Effect<WorkflowEvent, WorkflowState> onStart(WorkflowState s, Start c) {
        if (s.status() != WorkflowStatus.Status.NOT_STARTED) {
            if (c.replyTo() != null) c.replyTo().tell(new StartAck(true, s.version(), "already started"));
            if (s.finished() && s.parent() != null && ready) notifyParent(s);
            return Effect().none();
        }
        if (busy != null) return Effect().stash();
        busy = "start";
        if (c.inlineSpec() != null) {
            GraphSpec inline;
            try {
                inline = com.provenmap.kin.workflow.GraphSpecs.parse(c.inlineSpec()).withVersion(1);
            } catch (RuntimeException e) {
                ctx.getSelf().tell(new StartSpecLoaded(c, null, e));
                return Effect().none();
            }
            ctx.getSelf().tell(new StartSpecLoaded(c, inline, null));
            return Effect().none();
        }
        ctx.pipeToSelf(svc.spec(c.workflowId(), c.version()), (sp, err) -> new StartSpecLoaded(c, sp, unwrap(err)));
        return Effect().none();
    }

    private Effect<WorkflowEvent, WorkflowState> onStartSpecLoaded(WorkflowState s, StartSpecLoaded c) {
        busy = null;
        Start start = c.start();
        if (c.error() != null || c.spec() == null) {
            String msg = c.error() == null ? "No such workflow" : c.error().getMessage();
            if (start.replyTo() != null) start.replyTo().tell(new StartAck(false, 0, msg));
            return Effect().unstashAll();
        }
        GraphSpec sp = c.spec();
        JsonNode input = start.input() == null ? Json.object() : start.input();
        List<String> errors = SchemaValidator.validate(sp.inputSchema(), input);
        if (!errors.isEmpty()) {
            if (start.replyTo() != null) start.replyTo().tell(new StartAck(false, sp.version(),
                    "Input does not match the workflow's input schema: " + errors));
            return Effect().unstashAll();
        }
        this.spec = sp;
        this.ready = true;
        JsonNode state = input.isObject() ? input.deepCopy() : Json.object().set("input", input);
        PayloadRef inRef = PayloadRef.of(input);
        PayloadRef stRef = PayloadRef.of(state);
        PayloadRef specRef = start.inlineSpec() == null ? null : PayloadRef.of(start.inlineSpec());
        WorkflowStarted ev = new WorkflowStarted(sp.id(), sp.version(), inRef.id(), inRef.hash(), stRef.id(), stRef.hash(),
                start.subjectId(), start.parent(), start.agentOverrides() == null ? Map.of() : start.agentOverrides(),
                sp.start(), now(), start.startedBy(), specRef == null ? null : specRef.id());
        List<Payload> toStore = new ArrayList<>(List.of(inRef.payload(start.subjectId(), input), stRef.payload(start.subjectId(), state)));
        if (specRef != null) toStore.add(specRef.payload(start.subjectId(), start.inlineSpec()));
        storeAndPersist(toStore,
                List.of(ev), ns -> {
                    if (start.replyTo() != null) start.replyTo().tell(new StartAck(true, sp.version(), null));
                    publish("WorkflowStarted", Json.object().put("version", sp.version())
                            .put("subjectId", start.subjectId()).put("startedBy", start.startedBy())
                            .put("from", startedFrom(start.startedBy()))
                            .put("to", "workflow:" + sp.id()));
                });
        return Effect().none();
    }

    private void onRecovered(WorkflowState s) {
        svc.activity.publish("workflow", instanceId, "EntityStarted", Json.object().put("workflowId", s.workflowId())
                .put("status", s.status().name()));
        if (s.status() == WorkflowStatus.Status.NOT_STARTED) {
            ready = true;
            return;
        }
        Set<String> ids = s.referencedPayloads();
        ctx.pipeToSelf(loadSpecAndPayloads(s, ids),
                (pair, err) -> err != null ? new Loaded(null, null, ids, unwrap(err))
                        : new Loaded((GraphSpec) pair[0], castMap(pair[1]), ids, null));
    }

    /** The instance's spec (published, or the inline plan kept in the payload store) and its payloads. */
    private CompletableFuture<Object[]> loadSpecAndPayloads(WorkflowState s, Set<String> ids) {
        CompletableFuture<Map<String, JsonNode>> pf = svc.payloads.getAll(ids).toCompletableFuture();
        if (s.specRef() != null) {
            return pf.thenApply(m -> {
                JsonNode inline = m.get(s.specRef());
                if (inline == null) throw new IllegalStateException("The plan this instance runs was erased");
                return new Object[]{com.provenmap.kin.workflow.GraphSpecs.parse(inline).withVersion(s.version()), m};
            });
        }
        CompletableFuture<GraphSpec> sf = svc.spec(s.workflowId(), s.version()).toCompletableFuture();
        return sf.thenCombine(pf, (sp, m) -> new Object[]{sp, m});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, JsonNode> castMap(Object o) {
        return (Map<String, JsonNode>) o;
    }

    private Effect<WorkflowEvent, WorkflowState> onLoaded(WorkflowState s, Loaded c) {
        if (c.error() != null) {
            ctx.getLog().warn("Workflow {} could not load its spec or payloads, retrying: {}", instanceId, c.error().toString());
            Set<String> ids = c.requested();
            CompletableFuture<Object> delay = CompletableFuture.supplyAsync(() -> null,
                    CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS));
            ctx.pipeToSelf(delay.thenCompose(x -> loadSpecAndPayloads(s, ids)),
                    (pair, err) -> err != null ? new Loaded(null, null, ids, unwrap(err))
                            : new Loaded((GraphSpec) pair[0], castMap(pair[1]), ids, null));
            return Effect().none();
        }
        spec = c.spec();
        cache.putAll(c.payloads());
        ready = true;
        if (s.finished()) {
            if (s.parent() != null) notifyParent(s);
            ctx.setReceiveTimeout(svc.sessionIdleTimeout, new Idle());
        }
        if (s.running() && s.stateRef() != null && !cache.containsKey(s.stateRef())) {
            return persistNow(List.of(new WorkflowFailed("ERASED", "The workflow's data was erased", null, List.of(), now())),
                    this::onFinished).thenUnstashAll();
        }
        drive(s);
        return Effect().unstashAll();
    }

    // ------------------------------------------------------------------------------------------------
    // The driver
    // ------------------------------------------------------------------------------------------------

    private void drive(WorkflowState s) {
        if (!ready || busy != null || spec == null) return;
        if (!s.running()) {
            if (s.finished()) ctx.setReceiveTimeout(svc.sessionIdleTimeout, new Idle());
            return;
        }
        if (s.status() == WorkflowStatus.Status.COMPENSATING && s.tokens().isEmpty()) {
            storeAndPersist(List.of(), List.of(new CompensationFinished(s.compensationErrors(), now())), this::onFinished);
            return;
        }
        if (s.tokens().isEmpty()) {
            storeAndPersist(List.of(), List.of(new WorkflowFailed("NO_PATH", "Every branch ended without an end node",
                    null, List.of(), now())), this::onFinished);
            return;
        }
        for (Token t : s.tokens()) {
            if (actOn(s, t)) return;
        }
    }

    /** Acts on one token. Returns true if it started something that will call drive again. */
    private boolean actOn(WorkflowState s, Token t) {
        NodeSpec node = node(t.nodeId());
        switch (t.status()) {
            case READY -> {
                switch (node.type()) {
                    case "decision" -> decide(s, t, node);
                    case "join" -> storeAndPersist(List.of(), List.of(new DecisionTaken(t.stepKey(), node.id(), t.branch(),
                            node.next(), -1, waitsAtJoin(s, t, node.next()), now())), ns -> {});
                    case "parallel" -> fork(s, t, node);
                    case "end" -> end(s, t, node);
                    case "fail" -> storeAndPersist(List.of(), List.of(new WorkflowFailed("FAIL_NODE",
                            node.reason() == null ? "Reached fail node " + node.id() : node.reason(), node.id(),
                            compensations(s), now())), this::onFinished);
                    default -> startStep(s, t, node);
                }
                return true;
            }
            case WAITING_RETRY -> {
                if (t.retryAt() != null && t.retryAt().isAfter(now())) {
                    armRetry(t.retryAt());
                    return false;
                }
                startStep(s, t, node);
                return true;
            }
            case STARTED -> {
                if (issued.contains(t.stepKey() + "#" + t.attempt())) return false;
                return recover(s, t, node);
            }
            case WAITING_JOIN -> {
                ForkGroup g = s.forkOf(t.branch());
                if (g == null) return false;
                for (String b : g.branches()) {
                    boolean arrived = false;
                    for (Token other : s.tokens()) {
                        if (other.branch().equals(b) && other.status() == TokenStatus.WAITING_JOIN
                                && other.nodeId().equals(g.joinNode())) arrived = true;
                    }
                    if (!arrived) return false;
                }
                NodeSpec join = node(g.joinNode());
                storeAndPersist(List.of(), List.of(new BranchesJoined(g.joinNode(), g.parentBranch(), join.next(), now())),
                        ns -> publish("BranchesJoined", Json.object().put("join", g.joinNode())));
                return true;
            }
            case OUTCOME_UNKNOWN -> {
                return false;
            }
        }
        return false;
    }

    private void decide(WorkflowState s, Token t, NodeSpec node) {
        JsonNode ctxDoc = exprContext(s, null);
        String next = node.otherwise();
        int index = -1;
        for (int i = 0; i < node.branches().size(); i++) {
            NodeSpec.Branch b = node.branches().get(i);
            boolean match;
            try {
                match = svc.expressions.evaluateBoolean(b.when(), ctxDoc);
            } catch (RuntimeException e) {
                storeAndPersist(List.of(), List.of(new StepFailed(t.stepKey(), node.id(), t.branch(), 0, "EXPRESSION",
                        e.getMessage(), false, null, null, false, now()), new WorkflowFailed("EXPRESSION", e.getMessage(),
                        node.id(), compensations(s), now())), this::onFinished);
                return;
            }
            if (match) {
                next = b.next();
                index = i;
                break;
            }
        }
        String chosen = next;
        int idx = index;
        storeAndPersist(List.of(), List.of(new DecisionTaken(t.stepKey(), node.id(), t.branch(), chosen, idx,
                waitsAtJoin(s, t, chosen), now())), ns -> publish("DecisionTaken", Json.object()
                .put("nodeId", node.id()).put("next", chosen).put("branchIndex", idx)));
    }

    private void fork(WorkflowState s, Token t, NodeSpec node) {
        List<String> branches = new ArrayList<>();
        for (int i = 0; i < node.paths().size(); i++) branches.add(t.branch() + "." + node.id() + i);
        storeAndPersist(List.of(), List.of(new BranchesForked(t.stepKey(), node.id(), t.branch(), branches, node.paths(),
                node.join(), now())), ns -> publish("BranchesForked", Json.object().put("nodeId", node.id())
                .put("branches", branches.size())));
    }

    private void end(WorkflowState s, Token t, NodeSpec node) {
        JsonNode result;
        try {
            result = node.result() == null ? cache.get(s.stateRef()) : svc.expressions.evaluate(node.result(), exprContext(s, null));
        } catch (RuntimeException e) {
            storeAndPersist(List.of(), List.of(new WorkflowFailed("EXPRESSION", e.getMessage(), node.id(), compensations(s),
                    now())), this::onFinished);
            return;
        }
        if (result == null || result.isMissingNode()) result = Json.object();
        PayloadRef ref = PayloadRef.of(result);
        storeAndPersist(List.of(ref.payload(s.subjectId(), result)), List.of(new WorkflowCompleted(ref.id(), ref.hash(), now())),
                this::onFinished);
    }

    private void startStep(WorkflowState s, Token t, NodeSpec node) {
        JsonNode input;
        Instant at = now();
        Instant dueAt = null;
        try {
            input = node.input() == null ? cache.get(s.stateRef()) : svc.expressions.evaluate(node.input(), exprContext(s, null));
            if ("timer".equals(node.type())) {
                if (node.duration() != null) {
                    dueAt = at.plus(Duration.parse(node.duration()));
                } else {
                    JsonNode until = svc.expressions.evaluate(node.until(), exprContext(s, null));
                    dueAt = Instant.parse(until.asText());
                }
            } else if (node.timeout() != null) {
                dueAt = at.plus(Duration.parse(node.timeout()));
            } else if ("plan".equals(node.type()) && node.limits() != null && node.limits().timeout() != null) {
                dueAt = at.plus(Duration.parse(node.limits().timeout()));
            }
        } catch (RuntimeException e) {
            failStep(s, t, node, "INPUT", e.getMessage(), false);
            return;
        }
        if (input == null || input.isMissingNode()) input = Json.object();
        PayloadRef ref = PayloadRef.of(input);
        String taskId = Set.of("human", "task", "external", "tool", "plan").contains(node.type()) ? taskId(instanceId, t.stepKey()) : null;
        StepStarted ev = new StepStarted(t.stepKey(), node.id(), node.type(), t.branch(), t.attempt(), ref.id(), ref.hash(),
                instanceId + "/" + t.stepKey(), taskId, dueAt, at);
        storeAndPersist(List.of(ref.payload(s.subjectId(), input)), List.of(ev), ns -> {
            publish("StepStarted", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id())
                    .put("type", node.type()).put("attempt", t.attempt()).put("branch", t.branch())
                    .put("from", "workflow:" + s.workflowId()).put("to", stepTarget(node)));
            issue(ns, ns.token(t.stepKey()), node);
        });
    }

    /** Performs a started step's action. Every action here is safe to repeat for the same step and attempt. */
    private void issue(WorkflowState s, Token t, NodeSpec node) {
        issued.add(t.stepKey() + "#" + t.attempt());
        String spanKey = t.stepKey();
        if (!spans.containsKey(spanKey)) {
            spans.put(spanKey, svc.telemetry.startStep(s.workflowId(), instanceId, node.id()));
            spanStarts.put(spanKey, System.nanoTime());
        }
        JsonNode input = cache.get(t.inputRef());
        if (t.dueAt() != null && !"timer".equals(node.type()) && !"tool".equals(node.type())) {
            long ms = Math.max(0, Duration.between(now(), t.dueAt()).toMillis());
            timers.startSingleTimer("timeout-" + t.stepKey(), new StepTimedOut(t.stepKey(), t.attempt()), Duration.ofMillis(ms));
        }
        switch (node.type()) {
            case "agent" -> {
                String sessionId = "step".equals(node.session()) ? instanceId + "/" + t.stepKey() : instanceId;
                String turnId = instanceId + "/" + t.stepKey() + "/a" + t.attempt();
                Overrides ov = s.agentOverrides().getOrDefault(node.agent(), Overrides.NONE);
                svc.startTurn(node.agent(), sessionId, turnId, input, s.subjectId(),
                        new ReplyTarget.ToWorkflow(instanceId, t.stepKey(), t.attempt()), ov);
            }
            case "tool" -> {
                Tool tool = svc.tools.get(node.tool()).orElse(null);
                if (tool == null) {
                    ctx.getSelf().tell(new ToolReplied(t.stepKey(), t.attempt(), null,
                            new ToolException(ToolException.Kind.FATAL, "No tool named " + node.tool())));
                    return;
                }
                ToolInvocation inv = new ToolInvocation(node.tool(), input, instanceId + "/" + t.stepKey(),
                        "workflow:" + s.workflowId(), s.subjectId());
                Duration timeout = node.timeout() == null ? Duration.ofSeconds(30) : Duration.parse(node.timeout());
                Span span = svc.telemetry.startToolCall("workflow:" + s.workflowId(), node.tool());
                long startedNs = System.nanoTime();
                CompletableFuture<JsonNode> f;
                svc.toolCallBegan();
                try {
                    f = tool.invoke(inv).toCompletableFuture().orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
                } catch (RuntimeException e) {
                    f = CompletableFuture.failedFuture(e);
                }
                f.whenComplete((r, err) -> svc.toolCallEnded());
                ctx.pipeToSelf(f, (r, err) -> {
                    svc.telemetry.endToolCall(span, node.tool(), startedNs, err);
                    return new ToolReplied(t.stepKey(), t.attempt(), r, unwrap(err));
                });
            }
            case "human" -> svc.openTask(new HumanTask(t.taskId(), HumanTask.Kind.WORKFLOW_TASK, node.role(),
                    taskTitle(node), t.inputRef(), s.subjectId(), "workflow:" + s.workflowId() + "/" + instanceId,
                    stepStartedAt(s, t.stepKey()), t.dueAt(),
                    List.of(Decision.Kind.COMPLETE, Decision.Kind.APPROVE, Decision.Kind.REJECT)));
            case "task" -> assignTask(s, t, node);
            case "plan" -> issuePlan(s, t, node);
            case "external" -> {
                ExternalTaskHandler h = svc.externalHandlers.get(node.system());
                if (h == null) {
                    ctx.getSelf().tell(new DispatchFailed(t.stepKey(), t.attempt(),
                            new IllegalStateException("No handler for external system " + node.system())));
                    return;
                }
                ExternalTask task = new ExternalTask(t.taskId(), node.system(), s.workflowId(), instanceId, node.id(), input);
                CompletableFuture<Void> f;
                try {
                    f = h.dispatch(task).toCompletableFuture();
                } catch (RuntimeException e) {
                    f = CompletableFuture.failedFuture(e);
                }
                f.whenComplete((ok, err) -> {
                    if (err != null) ctx.getSelf().tell(new DispatchFailed(t.stepKey(), t.attempt(), unwrap(err)));
                });
            }
            case "timer" -> {
                long ms = Math.max(0, Duration.between(now(), t.dueAt()).toMillis());
                timers.startSingleTimer("timer-" + t.stepKey(), new TimerFired(t.stepKey(), t.attempt()), Duration.ofMillis(ms));
            }
            case "event" -> {
                String key;
                try {
                    JsonNode k = svc.expressions.evaluate(node.correlation(), exprContext(s, null));
                    if (k == null || k.isNull() || !k.isValueNode()) {
                        // Waiting on no key would never end: an event is always published with one.
                        throw new IllegalStateException("The correlation expression \"" + node.correlation()
                                + "\" gave no key to wait for");
                    }
                    key = k.asText();
                } catch (RuntimeException e) {
                    ctx.getSelf().tell(new CorrelationFailed(t.stepKey(), t.attempt(), e.getMessage()));
                    return;
                }
                svc.subscribeEvent(node.event(), key, instanceId, t.stepKey(), t.attempt());
            }
            case "subflow" -> svc.startSubflow(instanceId + "~" + t.stepKey(), node.workflow(), input, s.subjectId(),
                    new ParentRef(instanceId, t.stepKey(), t.attempt()), s.agentOverrides());
            default -> ctx.getLog().error("Workflow {}: cannot run node type {}", instanceId, node.type());
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Task nodes: assign by capability, then offer to the chosen participant
    // ------------------------------------------------------------------------------------------------

    /** Offers the task again to its recorded assignee, or asks the assigner for one. */
    private void assignTask(WorkflowState s, Token t, NodeSpec node) {
        if (t == null) return;
        if (t.assignee() != null) {
            offer(s, t, node);
            return;
        }
        String capability = t.escalated() && node.escalateTo() != null ? node.escalateTo() : node.assignTo().capability();
        JsonNode input = cache.get(t.inputRef());
        CompletableFuture<com.provenmap.kin.participant.internal.Assigner.Choice> f;
        try {
            f = svc.assigner.choose(s.workflowId(), node.id(), capability, node.assignTo().kinds(), node.assignTo().when(),
                    input, t.declined()).toCompletableFuture();
        } catch (RuntimeException e) {
            f = CompletableFuture.failedFuture(e);
        }
        ctx.pipeToSelf(f, (choice, err) -> new AssignmentChosen(t.stepKey(), t.attempt(),
                choice == null || choice.participant() == null ? null : choice.participant().toString(),
                choice == null ? null : choice.reason(), unwrap(err)));
    }

    private String fallbackRole(Token t, NodeSpec node) {
        if (node.role() != null) return node.role();
        return t.escalated() && node.escalateTo() != null ? node.escalateTo() : node.assignTo().capability();
    }

    /** Sends the task to its assignee: a person's inbox, a role's inbox, or an agent turn. Safe to repeat. */
    private void offer(WorkflowState s, Token t, NodeSpec node) {
        String who = t.assignee();
        if (who.startsWith("role|")) {
            svc.openTask(new HumanTask(t.taskId(), HumanTask.Kind.WORKFLOW_TASK, who.substring(5), taskTitle(node),
                    t.inputRef(), s.subjectId(), "workflow:" + s.workflowId() + "/" + instanceId,
                    stepStartedAt(s, t.stepKey()), t.dueAt(),
                    List.of(Decision.Kind.COMPLETE, Decision.Kind.APPROVE, Decision.Kind.REJECT)));
            return;
        }
        com.provenmap.kin.participant.ParticipantId p = com.provenmap.kin.participant.ParticipantId.parse(who);
        if (p.kind() == com.provenmap.kin.participant.ParticipantId.Kind.AGENT) {
            String turnId = instanceId + "/" + t.stepKey() + "/a" + t.attempt();
            Overrides ov = s.agentOverrides().getOrDefault(p.id(), Overrides.NONE);
            svc.startTurn(p.id(), instanceId + "/" + t.stepKey(), turnId, cache.get(t.inputRef()), s.subjectId(),
                    new ReplyTarget.ToWorkflow(instanceId, t.stepKey(), t.attempt()), ov);
            return;
        }
        if (p.kind() == com.provenmap.kin.participant.ParticipantId.Kind.ROBOT) {
            svc.assignRobotTask(p.id(), t.taskId(), instanceId, t.stepKey(), t.attempt(), node.assignTo().capability(),
                    cache.get(t.inputRef()));
            return;
        }
        svc.openTask(new HumanTask(t.taskId(), HumanTask.Kind.WORKFLOW_TASK, node.role(), taskTitle(node), t.inputRef(),
                s.subjectId(), "workflow:" + s.workflowId() + "/" + instanceId, stepStartedAt(s, t.stepKey()), t.dueAt(),
                List.of(Decision.Kind.COMPLETE, Decision.Kind.APPROVE, Decision.Kind.REJECT), p));
    }

    /** True if {@code by} is the assignee, written as {@code person:p-1} or {@code p-1}. */
    private static boolean holds(String assignee, String by) {
        if (assignee == null || by == null || assignee.startsWith("role|")) return false;
        return assignee.equals(by) || assignee.substring(assignee.indexOf(':') + 1).equals(by);
    }

    /**
     * An agent's answer as a task node result, shaped like a person's decision so the rest of the graph reads
     * the same fields whoever took the task: {@code {decision, by, note, data}}.
     */
    private static JsonNode agentDecision(String agent, JsonNode output) {
        ObjectNode result = Json.object();
        String decision = "COMPLETE";
        String note = null;
        if (output != null && output.isObject()) {
            String d = output.path("decision").asText("").toUpperCase();
            if (Set.of("APPROVE", "REJECT", "COMPLETE").contains(d)) decision = d;
            if (output.hasNonNull("note")) note = output.get("note").asText();
            else if (output.hasNonNull("reason")) note = output.get("reason").asText();
        }
        result.put("decision", decision).put("by", agent);
        if (note != null) result.put("note", note);
        result.set("data", output == null ? Json.object() : output);
        return result;
    }

    private static String taskTitle(NodeSpec node) {
        return node.title() == null ? "Task: " + (node.name() == null ? node.id() : node.name()) : node.title();
    }

    /** When the step started, so a task opened again after recovery is identical to the first. */
    private Instant stepStartedAt(WorkflowState s, String stepKey) {
        for (int i = s.steps().size() - 1; i >= 0; i--) {
            StepRecord r = s.steps().get(i);
            if (r.stepKey().equals(stepKey) && r.startedAt() != null) return r.startedAt();
        }
        return now();
    }

    // ------------------------------------------------------------------------------------------------
    // Plan nodes
    // ------------------------------------------------------------------------------------------------

    /** Errors or failures to tell the planner on its next try, by step. Lost on a crash, which only shortens the hint. */
    private final Map<String, JsonNode> planFeedback = new HashMap<>();

    /** Acts on a plan node's phase: ask the planner, wait for a person's approval, or run the accepted plan. */
    private void issuePlan(WorkflowState s, Token t, NodeSpec node) {
        String phase = t.phase() == null ? "PLANNING#0" : t.phase();
        if (phase.startsWith("PLANNING")) {
            int tries = WorkflowState.planAttempts(t);
            ObjectNode in = Json.object().put("goal", node.goal());
            JsonNode nodeInput = cache.get(t.inputRef());
            in.set("input", nodeInput == null ? Json.object() : nodeInput);
            NodeSpec.PlanAllow allow = node.allow();
            ObjectNode allowed = in.putObject("allowed");
            allowed.set("nodeTypes", Json.toJson(com.provenmap.kin.workflow.PlanCompiler.DEFAULT_TYPES.stream()
                    .filter(x -> allow.nodeTypes() == null || allow.nodeTypes().contains(x)).toList()));
            allowed.set("tools", Json.toJson(allow.tools() == null ? List.of() : allow.tools().stream().map(NodeSpec.PlanTool::tool).toList()));
            if (allow.agents() != null) allowed.set("agents", Json.toJson(allow.agents()));
            if (allow.external() != null) allowed.set("external", Json.toJson(allow.external()));
            if (allow.events() != null) allowed.set("events", Json.toJson(allow.events()));
            in.put("maxSteps", node.limits() == null ? 12 : node.limits().steps());
            in.set("planSchema", com.provenmap.kin.workflow.PlanCompiler.plannerSchema(node));
            in.put("planVersion", t.planVersion() + 1).put("try", tries + 1);
            JsonNode feedback = planFeedback.get(t.stepKey());
            if (feedback != null) in.set("feedback", feedback);
            String turnId = instanceId + "/" + t.stepKey() + "/a" + t.attempt() + "/plan-v" + (t.planVersion() + 1) + "-" + tries;
            svc.startTurn(node.agent(), instanceId + "/" + t.stepKey() + "/planner", turnId, in, s.subjectId(),
                    new ReplyTarget.ToWorkflow(instanceId, t.stepKey(), t.attempt()), Overrides.NONE);
            return;
        }
        if ("APPROVING".equals(phase)) {
            svc.openTask(new HumanTask(t.taskId(), HumanTask.Kind.WORKFLOW_TASK, node.approvePlan().role(),
                    "Approve plan v" + t.planVersion() + ": " + (node.name() == null ? node.id() : node.name()),
                    t.planRef(), s.subjectId(), "workflow:" + s.workflowId() + "/" + instanceId, stepStartedAt(s, t.stepKey()),
                    t.dueAt(), List.of(Decision.Kind.APPROVE, Decision.Kind.REJECT, Decision.Kind.COMPLETE)));
            return;
        }
        if ("RUNNING".equals(phase)) {
            JsonNode planned = cache.get(t.planRef());
            if (planned == null) {
                failStep(s, t, node, "ERASED", "The accepted plan was erased", false);
                return;
            }
            JsonNode input = cache.get(t.inputRef());
            svc.startPlan(planChildId(t), planned.path("spec"), input == null ? Json.object() : input, s.subjectId(),
                    new ParentRef(instanceId, t.stepKey(), t.attempt()), s.agentOverrides());
        }
    }

    /** The child instance that runs plan version n: {@code <instance>~<step>}, then {@code ~v2}, {@code ~v3}. */
    private String planChildId(Token t) {
        return instanceId + "~" + t.stepKey() + (t.planVersion() <= 1 ? "" : "~v" + t.planVersion());
    }

    private com.provenmap.kin.workflow.PlanCompiler planCompiler() {
        return new com.provenmap.kin.workflow.PlanCompiler(new com.provenmap.kin.workflow.SpecValidator(svc.expressions,
                svc.agents, svc.tools, svc.externalHandlers.keySet(), null));
    }

    private String planSpecId(WorkflowState s, NodeSpec node, int version) {
        return (s.workflowId() + "--" + node.id() + "-plan-v" + version).replaceAll("[^A-Za-z0-9_.-]", "-");
    }

    /** The planner answered: check the plan, then run it, ask for approval, or send it back with the errors. */
    private void onPlanWritten(WorkflowState s, Token t, NodeSpec node, TurnResult r) {
        if (t.phase() != null && !t.phase().startsWith("PLANNING")) return;
        String expected = instanceId + "/" + t.stepKey() + "/a" + t.attempt() + "/plan-v" + (t.planVersion() + 1) + "-"
                + WorkflowState.planAttempts(t);
        if (r.turnId() != null && !r.turnId().equals(expected)) return; // an older planner answer
        if (!r.completed()) {
            failStep(s, t, node, "PLANNER_" + r.failureKind(), r.message(),
                    Set.of("MODEL_FAILURE", "BUSY").contains(r.failureKind()));
            return;
        }
        int version = t.planVersion() + 1;
        com.provenmap.kin.workflow.PlanCompiler.Result res = planCompiler().compile(planSpecId(s, node, version), node, r.output());
        if (!res.ok()) {
            rejectPlan(s, t, node, "checker", res.errors());
            return;
        }
        acceptCompiled(s, t, node, res, version, r.output(), needsApproval(s, t, node), "planner", null);
    }

    private boolean needsApproval(WorkflowState s, Token t, NodeSpec node) {
        if (node.approvePlan() == null) return false;
        if (node.approvePlan().when() == null) return true;
        ObjectNode c = Json.object();
        JsonNode in = cache.get(t.inputRef());
        c.set("input", in == null ? Json.object() : in);
        c.set("state", cache.get(s.stateRef()) == null ? Json.object() : cache.get(s.stateRef()));
        try {
            return svc.expressions.evaluateBoolean(node.approvePlan().when(), c);
        } catch (RuntimeException e) {
            return true; // when in doubt, a person looks
        }
    }

    /** Records a checked plan: PlanProposed, and PlanAccepted too unless a person must approve it first. */
    private void acceptCompiled(WorkflowState s, Token t, NodeSpec node, com.provenmap.kin.workflow.PlanCompiler.Result res,
                                int version, JsonNode written, boolean approval, String acceptedBy,
                                ActorRef<Ack> replyTo) {
        ObjectNode doc = Json.object().put("goal", node.goal()).put("version", version);
        doc.set("plan", written);
        doc.set("spec", res.spec());
        doc.set("guardrails", Json.toJson(res.guardrails()));
        PayloadRef ref = PayloadRef.of(doc);
        String planner = node.agent();
        String plannerVersion = svc.agents.latest(planner).map(com.provenmap.kin.agent.AgentDefinition::version).orElse(null);
        List<WorkflowEvent> events = new ArrayList<>();
        events.add(new PlanProposed(t.stepKey(), version, ref.id(), ref.hash(), approval, planner, plannerVersion, now()));
        if (!approval) events.add(new PlanAccepted(t.stepKey(), version, ref.id(), ref.hash(), acceptedBy, now()));
        planFeedback.remove(t.stepKey());
        String taskId = t.taskId();
        storeAndPersist(List.of(ref.payload(s.subjectId(), doc)), events, ns -> {
            publish(approval ? "PlanProposed" : "PlanAccepted", Json.object().put("stepKey", t.stepKey())
                    .put("nodeId", node.id()).put("version", version).put("steps", res.spec().path("nodes").size())
                    .put("child", instanceId + "~" + t.stepKey() + (version <= 1 ? "" : "~v" + version)));
            if (!approval && replyTo != null) svc.closeTask(taskId, acceptedBy);
            if (replyTo != null) replyTo.tell(new Ack(true, null));
            issuePlan(ns, ns.token(t.stepKey()), node);
        });
    }

    /** Sends a plan back for another try, or fails the step when the tries are used up. */
    private void rejectPlan(WorkflowState s, Token t, NodeSpec node, String by, List<String> errors) {
        int tries = WorkflowState.planAttempts(t) + 1;
        int max = node.limits() == null ? 3 : node.limits().attempts();
        String reason = String.join("; ", errors);
        if (tries >= max) {
            failStep(s, t, node, "PLAN_INVALID", "No acceptable plan after " + tries + " tries: " + reason, false);
            return;
        }
        planFeedback.put(t.stepKey(), Json.object().put("rejectedBy", by).set("errors", Json.toJson(errors)));
        storeAndPersist(List.of(), List.of(new PlanRejected(t.stepKey(), t.planVersion() + 1, by, reason, now())), ns -> {
            publish("PlanRejected", Json.object().put("stepKey", t.stepKey()).put("by", by).put("reason", reason));
            issuePlan(ns, ns.token(t.stepKey()), node);
        });
    }

    /** A person decided on a proposed plan: approve it, reject it, or send an edited plan (COMPLETE with data.plan). */
    private void onPlanDecision(WorkflowState s, Token t, NodeSpec node, Decision d, String by, ActorRef<Ack> replyTo) {
        String taskId = t.taskId();
        switch (d.kind()) {
            case APPROVE -> storeAndPersist(List.of(), List.of(new PlanAccepted(t.stepKey(), t.planVersion(), t.planRef(),
                    null, by, now())), ns -> {
                svc.closeTask(taskId, by);
                replyTo.tell(new Ack(true, null));
                publish("PlanAccepted", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id())
                        .put("version", t.planVersion()).put("by", by).put("child", planChildId(t)));
                issuePlan(ns, ns.token(t.stepKey()), node);
            });
            case REJECT -> {
                svc.closeTask(taskId, by);
                replyTo.tell(new Ack(true, null));
                rejectPlan(s, t, node, by, List.of(d.note() == null ? "Rejected by " + by : d.note()));
            }
            case COMPLETE -> {
                JsonNode edited = d.data() == null ? null : d.data().get("plan");
                if (edited == null) {
                    replyTo.tell(new Ack(false, "To edit the plan, send COMPLETE with data.plan"));
                    return;
                }
                com.provenmap.kin.workflow.PlanCompiler.Result res = planCompiler().compile(planSpecId(s, node, t.planVersion()), node, edited);
                if (!res.ok()) {
                    replyTo.tell(new Ack(false, "The edited plan does not pass the checks: " + String.join("; ", res.errors())));
                    return;
                }
                // An edited plan is a new version of this plan, accepted by the person who edited it.
                Token prior = new Token(t.branch(), t.stepKey(), t.nodeId(), t.attempt(), t.status(), t.inputRef(), t.taskId(),
                        t.dueAt(), t.retryAt(), t.escalated(), t.assignee(), t.declined(), t.phase(), t.planRef(), t.planVersion() - 1);
                acceptCompiled(s, prior, node, res, t.planVersion(), edited, false, by, replyTo);
            }
            default -> replyTo.tell(new Ack(false, "A plan approval takes APPROVE, REJECT or COMPLETE with data.plan"));
        }
    }

    /** The plan's child instance ended: its result is the node's output, or it failed and the node may re-plan. */
    private void onPlanFinished(WorkflowState s, Token t, NodeSpec node, WorkflowResult result) {
        if (result.status() == WorkflowStatus.Status.COMPLETED) {
            finishStep(s, t, node, result.result() == null ? Json.object() : result.result());
            return;
        }
        int replans = t.planVersion() - 1;
        if (node.replan() != null && replans < node.replan().maxTimes()) {
            String childId = planChildId(t);
            String failure = result.failureKind() + ": " + result.failure();
            CompletableFuture<ResultReply> details = svc.sharding().entityRefFor(TYPE_KEY, childId)
                    .<ResultReply>ask(GetResult::new, svc.askTimeout).toCompletableFuture();
            ctx.pipeToSelf(details, (rr, err) -> {
                ObjectNode fb = Json.object().put("previousPlanFailed", failure);
                if (rr != null && rr.state() != null) fb.set("finishedState", rr.state());
                if (rr != null && rr.status() != null) {
                    List<String> done = new ArrayList<>();
                    for (WorkflowStatus.Step st : rr.status().steps()) if ("FINISHED".equals(st.status())) done.add(st.nodeId());
                    fb.set("finishedSteps", Json.toJson(done));
                }
                fb.put("instruction", "Plan only the remaining work. Finished steps are done and must not be repeated.");
                return new ReplanReady(t.stepKey(), t.attempt(), t.planVersion(), failure, fb);
            });
            return;
        }
        failStep(s, t, node, "PLAN_" + result.status(), result.failure(), false);
    }

    private boolean recover(WorkflowState s, Token t, NodeSpec node) {
        if ("tool".equals(node.type()) && !isIdempotent(node)) {
            outcomeUnknown(s, t, node, "The node stopped while the tool call was running");
            return true;
        }
        if (t.inputRef() != null && !cache.containsKey(t.inputRef())) {
            failStep(s, t, node, "ERASED", "The step's input was erased", false);
            return true;
        }
        issue(s, t, node);
        return false;
    }

    private boolean isIdempotent(NodeSpec node) {
        return svc.tools.get(node.tool()).map(tool -> tool.descriptor().repeatable()).orElse(false);
    }

    private void outcomeUnknown(WorkflowState s, Token t, NodeSpec node, String reason) {
        String taskId = taskId(instanceId, t.stepKey());
        ObjectNode details = Json.object().put("workflowId", s.workflowId()).put("instanceId", instanceId)
                .put("nodeId", node.id()).put("tool", node.tool()).put("reason", reason)
                .put("idempotencyKey", instanceId + "/" + t.stepKey());
        details.set("args", cache.get(t.inputRef()));
        PayloadRef ref = PayloadRef.of(details);
        HumanTask task = new HumanTask(taskId, HumanTask.Kind.OUTCOME_UNKNOWN, "operator",
                "Did " + node.tool() + " take effect? (" + s.workflowId() + ")", ref.id(), s.subjectId(),
                "workflow:" + s.workflowId() + "/" + instanceId, now(), null,
                List.of(Decision.Kind.MARK_DONE, Decision.Kind.RETRY, Decision.Kind.FAIL));
        storeAndPersist(List.of(ref.payload(s.subjectId(), details)), List.of(new StepOutcomeUnknown(t.stepKey(), node.id(),
                t.branch(), taskId, ref.id(), reason, now())), ns -> {
            svc.openTask(task);
            publish("StepOutcomeUnknown", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id()));
        });
    }

    // ------------------------------------------------------------------------------------------------
    // Finishing and failing steps
    // ------------------------------------------------------------------------------------------------

    private void finishStep(WorkflowState s, Token t, NodeSpec node, JsonNode result) {
        finishStep(s, t, node, result, List.of(), ns -> {});
    }

    private void finishStep(WorkflowState s, Token t, NodeSpec node, JsonNode result, Consumer<WorkflowState> after) {
        finishStep(s, t, node, result, List.of(), after);
    }

    private void finishStep(WorkflowState s, Token t, NodeSpec node, JsonNode result, List<WorkflowEvent> before,
                            Consumer<WorkflowState> after) {
        timers.cancel("timeout-" + t.stepKey());
        JsonNode current = cache.get(s.stateRef());
        JsonNode newState = Json.withValueAt(current == null ? Json.object() : current, node.outputPath(), result);
        PayloadRef resRef = PayloadRef.of(result);
        PayloadRef stRef = PayloadRef.of(newState);
        String next;
        boolean compensation = WorkflowState.COMPENSATION.equals(t.branch());
        if (compensation) {
            next = s.compensationQueue().isEmpty() ? null : s.compensationQueue().get(0);
        } else {
            next = node.next();
        }
        List<WorkflowEvent> events = new ArrayList<>(before);
        events.add(new StepFinished(t.stepKey(), node.id(), t.branch(), resRef.id(), resRef.hash(), stRef.id(),
                stRef.hash(), next, !compensation && waitsAtJoin(s, t, next), now()));
        storeAndPersist(List.of(resRef.payload(s.subjectId(), result), stRef.payload(s.subjectId(), newState)), events, ns -> {
            endSpan(t.stepKey(), s.workflowId(), node.id(), "ok");
            publish("StepFinished", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id())
                    .put("next", next).put("branch", t.branch()));
            after.accept(ns);
        });
    }

    private void failStep(WorkflowState s, Token t, NodeSpec node, String kind, String message, boolean retryable) {
        failStep(s, t, node, kind, message, retryable, List.of(), ns -> {});
    }

    private void failStep(WorkflowState s, Token t, NodeSpec node, String kind, String message, boolean retryable,
                          List<WorkflowEvent> before, Consumer<WorkflowState> after) {
        timers.cancel("timeout-" + t.stepKey());
        Instant at = now();
        int maxAttempts = node.retry() == null ? 1 : node.retry().maxAttempts();
        int attemptsSoFar = t.attempt() + 1;
        List<WorkflowEvent> events = new ArrayList<>(before);
        boolean compensation = WorkflowState.COMPENSATION.equals(t.branch());
        boolean ends = false;
        if (retryable && attemptsSoFar < maxAttempts) {
            Instant retryAt = at.plus(backoff(node, attemptsSoFar));
            events.add(new StepFailed(t.stepKey(), node.id(), t.branch(), t.attempt(), kind, message, true, retryAt, null,
                    false, at));
        } else if (compensation) {
            String next = s.compensationQueue().isEmpty() ? null : s.compensationQueue().get(0);
            events.add(new StepFailed(t.stepKey(), node.id(), t.branch(), t.attempt(), kind, message, false, null, next,
                    false, at));
        } else if (node.onError() != null) {
            events.add(new StepFailed(t.stepKey(), node.id(), t.branch(), t.attempt(), kind, message, false, null,
                    node.onError(), waitsAtJoin(s, t, node.onError()), at));
        } else {
            events.add(new StepFailed(t.stepKey(), node.id(), t.branch(), t.attempt(), kind, message, false, null, null,
                    false, at));
            events.add(new WorkflowFailed(kind, "Step " + node.id() + " failed: " + message, node.id(), compensations(s), at));
            ends = true;
        }
        boolean finishedWorkflow = ends;
        storeAndPersist(List.of(), events, ns -> {
            if (!events.stream().anyMatch(e -> e instanceof StepFailed sf && sf.willRetry())) {
                endSpan(t.stepKey(), s.workflowId(), node.id(), "failed");
            }
            publish("StepFailed", Json.object().put("stepKey", t.stepKey()).put("nodeId", node.id()).put("kind", kind)
                    .put("message", message));
            after.accept(ns);
            if (finishedWorkflow) onFinished(ns);
        });
    }

    /** Compensation nodes of the finished steps, most recent first. */
    private List<String> compensations(WorkflowState s) {
        List<String> out = new ArrayList<>();
        List<StepRecord> steps = s.steps();
        for (int i = steps.size() - 1; i >= 0; i--) {
            StepRecord r = steps.get(i);
            if (!"FINISHED".equals(r.status()) || WorkflowState.COMPENSATION.equals(r.branch())) continue;
            spec.node(r.nodeId()).map(NodeSpec::compensate).ifPresent(out::add);
        }
        return out;
    }

    private boolean waitsAtJoin(WorkflowState s, Token t, String next) {
        if (next == null) return false;
        ForkGroup g = s.forkOf(t.branch());
        return g != null && g.joinNode().equals(next);
    }

    private Duration backoff(NodeSpec node, int nextAttempt) {
        Duration base = node.retry() == null || node.retry().backoff() == null ? Duration.ofSeconds(1)
                : Duration.parse(node.retry().backoff());
        Duration max = node.retry() == null || node.retry().maxBackoff() == null ? Duration.ofMinutes(1)
                : Duration.parse(node.retry().maxBackoff());
        long ms = base.toMillis() * (1L << Math.min(20, Math.max(0, nextAttempt - 1)));
        return Duration.ofMillis(Math.min(ms, max.toMillis()));
    }

    private void onFinished(WorkflowState ns) {
        if (!ns.finished()) return;
        JsonNode result = ns.resultRef() == null ? null : cache.get(ns.resultRef());
        WorkflowResult wr = new WorkflowResult(instanceId, ns.workflowId(), ns.version(), ns.status(), result,
                ns.failureKind(), ns.failure());
        publish(ns.status() == WorkflowStatus.Status.COMPLETED ? "WorkflowCompleted" : "Workflow" + titleCase(ns.status().name()),
                Json.object().put("status", ns.status().name()).put("failureKind", ns.failureKind()));
        svc.listener.onWorkflowFinished(wr);
        for (String key : new ArrayList<>(spans.keySet())) endSpan(key, ns.workflowId(), "", ns.status().name());
        if (ns.parent() != null) notifyParent(ns);
    }

    private void notifyParent(WorkflowState s) {
        if (parentNotified || s.parent() == null) return;
        parentNotified = true;
        JsonNode result = s.resultRef() == null ? null : cache.get(s.resultRef());
        svc.notifyParent(s.parent(), new WorkflowResult(instanceId, s.workflowId(), s.version(), s.status(), result,
                s.failureKind(), s.failure()));
    }

    private static String titleCase(String s) {
        return s.charAt(0) + s.substring(1).toLowerCase();
    }

    private void endSpan(String key, String workflowId, String nodeId, String outcome) {
        Span sp = spans.remove(key);
        Long started = spanStarts.remove(key);
        if (sp != null) svc.telemetry.endStep(sp, workflowId, nodeId, started == null ? System.nanoTime() : started, outcome);
    }

    // ------------------------------------------------------------------------------------------------
    // Store payloads, then persist events, then act
    // ------------------------------------------------------------------------------------------------

    private void storeAndPersist(List<Payload> payloads, List<WorkflowEvent> events, Consumer<WorkflowState> after) {
        busy = "store";
        for (Payload p : payloads) cache.put(p.id(), p.body());
        pipeStore(payloads, events, after, 1);
    }

    private void pipeStore(List<Payload> payloads, List<WorkflowEvent> events, Consumer<WorkflowState> after, int attempt) {
        if (payloads.isEmpty()) {
            ctx.getSelf().tell(new Stored(payloads, events, after, null, attempt));
            return;
        }
        ctx.pipeToSelf(svc.payloads.putAll(payloads), (ok, err) -> new Stored(payloads, events, after, unwrap(err), attempt));
    }

    private Effect<WorkflowEvent, WorkflowState> onStored(WorkflowState s, Stored c) {
        if (c.error() != null) {
            if (c.attempt() >= 5) throw new IllegalStateException("Payload store failed " + c.attempt() + " times", c.error());
            ctx.getLog().warn("Workflow {} could not write payloads (attempt {}): {}", instanceId, c.attempt(), c.error().toString());
            timers.startSingleTimer("store-again", new StoreAgain(c.payloads(), c.events(), c.after(), c.attempt() + 1),
                    Duration.ofMillis(250L * c.attempt()));
            return Effect().none();
        }
        return persistNow(c.events(), c.after()).thenUnstashAll();
    }

    private EffectBuilder<WorkflowEvent, WorkflowState> persistNow(List<WorkflowEvent> events, Consumer<WorkflowState> after) {
        return Effect().persist(events).thenRun(ns -> {
            busy = null;
            after.accept(ns);
            drive(ns);
        });
    }

    // ------------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------------

    private NodeSpec node(String id) {
        return spec.node(id).orElseThrow(() -> new IllegalStateException("Node " + id + " is not in "
                + spec.id() + " version " + spec.version()));
    }

    private JsonNode exprContext(WorkflowState s, JsonNode result) {
        ObjectNode c = Json.object();
        JsonNode st = cache.get(s.stateRef());
        c.set("state", st == null ? Json.object() : st);
        JsonNode in = cache.get(s.inputRef());
        c.set("input", in == null ? Json.object() : in);
        c.set("instance", Json.object().put("id", instanceId).put("workflowId", s.workflowId())
                .put("version", s.version()).put("subjectId", s.subjectId()));
        if (result != null) c.set("result", result);
        return c;
    }

    private void armRetry(Instant at) {
        long ms = Math.max(10, Duration.between(now(), at).toMillis());
        timers.startSingleTimer("retry", new RetryTick(), Duration.ofMillis(ms));
    }

    /** Where a new instance came from, for the work map: a trigger, the application, or nothing for a plan's child. */
    private static String startedFrom(String startedBy) {
        if (startedBy == null) return "app:application";
        if (startedBy.startsWith("trigger:")) return startedBy.replaceFirst("^trigger:([^/]+).*$", "trigger:$1");
        if (startedBy.startsWith("plan:")) return null;
        return "app:application";
    }

    /** Who a step hands work to, for the viewer's work map; null for steps that stay inside the workflow. */
    private static String stepTarget(NodeSpec node) {
        return switch (node.type()) {
            case "agent", "plan" -> node.agent() == null ? null : "agent:" + node.agent();
            case "tool" -> "tool:" + node.tool();
            case "human" -> "role:" + node.role();
            case "external" -> "system:" + node.system();
            case "subflow" -> "workflow:" + node.workflow();
            default -> null;
        };
    }

    private void publish(String kind, ObjectNode data) {
        data.put("workflowId", spec == null ? null : spec.id());
        svc.activity.publish("workflow", instanceId, kind, data);
    }

    private Instant now() {
        return svc.clock.instant();
    }

    private static Throwable unwrap(Throwable t) {
        while (t instanceof CompletionException && t.getCause() != null) t = t.getCause();
        return t;
    }
}
