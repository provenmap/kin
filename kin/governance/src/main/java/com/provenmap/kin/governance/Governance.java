package com.provenmap.kin.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.governance.internal.PolicyEntity;
import com.provenmap.kin.inbox.TaskEntity;
import com.provenmap.kin.internal.Services;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.workflow.WorkflowStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Every control people use to run the application, checked against the caller's roles and scopes and written to
 * the audit log. The console's API calls only these methods, so whatever the console can do can be scripted.
 *
 * <p>A call the principal may not make fails with {@link NotAllowedException} ({@code forbidden = true}) and is
 * recorded as {@code REFUSED}. A call missing a required reason fails the same way with {@code forbidden = false}
 * and is not recorded. An action runs only after the audit log has taken an entry that says it is starting; if the log
 * cannot be written, the call fails with an {@link IllegalStateException} and nothing is done. Pausing and cancelling
 * ({@link ControlAction#stops()}) go ahead without that entry, and the outcome's message says so.
 */
public final class Governance {

    /** What a control did. {@code after} is the target's state after the action, when there is one to show. */
    public record Outcome(boolean done, String message, JsonNode after) {

        static Outcome of(boolean done, String message) {
            return new Outcome(done, message, null);
        }
    }

    private final Kin runtime;
    private final Services svc;
    private final GovernanceExtension ext;
    private final AuditLog audit;

    Governance(Kin runtime, GovernanceExtension ext, AuditLog audit) {
        this.runtime = runtime;
        this.svc = runtime.services();
        this.ext = ext;
        this.audit = audit;
    }

    /**
     * The extension to add to the runtime's builder, with the audit log kept in the journal (one entity per day):
     * {@code Kin.builder(system).extension(Governance.extension())}. Every node must add it.
     */
    public static GovernanceExtension extension() {
        return new GovernanceExtension(null);
    }

    /** The same, with the audit log written somewhere else. */
    public static GovernanceExtension extension(AuditLog auditLog) {
        return new GovernanceExtension(auditLog);
    }

    /** The controls of a runtime started with {@link #extension()}. */
    public static Governance of(Kin runtime) {
        return find(runtime).orElseThrow(() -> new IllegalStateException(
                "Governance is not installed: add .extension(Governance.extension()) to the Kin builder"));
    }

    /** The controls, or empty when the runtime was started without governance. */
    public static java.util.Optional<Governance> find(Kin runtime) {
        return runtime.extension(GovernanceExtension.class).map(GovernanceExtension::governance);
    }

    public AuditLog auditLog() {
        return audit;
    }

    // ------------------------------------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------------------------------------

    /** The policy in force on this node, for code; people read it through {@link #policy(Principal)}. */
    public Policy policyInForce() {
        return ext.cache().current();
    }

    /** The policy in force on this node. */
    public Policy policy(Principal who) {
        require(who, ControlAction.VIEW, Target.policy());
        return ext.cache().current();
    }

    /** The newest policy versions first, with who changed what and why. */
    public CompletionStage<List<PolicyVersion>> policyHistory(Principal who, int limit) {
        require(who, ControlAction.VIEW, Target.policy());
        return policyEntity().<PolicyEntity.History>ask(r -> new PolicyEntity.GetHistory(limit, r), svc.askTimeout)
                .thenApply(PolicyEntity.History::versions);
    }

    /**
     * Audit entries the principal may see: all of them for an unscoped role, else those whose target is in scope,
     * checked as for any other read. An entry recorded before entries carried their workflow and role is shown to a
     * scoped principal only when its target names the agent or workflow. A policy change is recorded with the whole
     * policy; a principal who may not see that gets the settings of the agents and workflows in scope.
     */
    public CompletionStage<List<AuditEntry>> audit(Principal who, AuditQuery query) {
        if (!who.has(ConsoleRole.VIEWER)) throw new NotAllowedException(who.id() + " has no console role", true);
        int limit = query.limit() <= 0 ? AuditQuery.DEFAULT_LIMIT : query.limit();
        // The log knows nothing of scopes, so a limit there would count entries this principal may not see.
        boolean all = who.grants().stream().anyMatch(g -> g.scope().equals(Scope.all()));
        return audit.search(all ? query : query.limit(Integer.MAX_VALUE)).thenApply(list -> list.stream()
                .filter(e -> who.may(ControlAction.VIEW, e.scopeTarget()))
                .limit(limit)
                .map(e -> !ControlAction.CHANGE_POLICY.name().equals(e.action()) ? e
                        : e.withState(policySeenBy(who, e.before()), policySeenBy(who, e.after())))
                .toList());
    }

    /**
     * {@link #audit} for entries the person takes away, such as a file. The export itself is recorded, and so is a
     * refused one.
     */
    public CompletionStage<List<AuditEntry>> exportAudit(Principal who, AuditQuery query) {
        Target log = new Target("audit", "audit", null, null, null, null);
        if (!who.has(ConsoleRole.VIEWER)) return refuse(who, ControlAction.EXPORT_AUDIT, log, null);
        return audit(who, query).thenApply(list -> {
            record(read(who, ControlAction.EXPORT_AUDIT, log, list.size() + " entries"));
            return list;
        });
    }

    /** How long the same person opening the same task again is not recorded again. */
    private static final java.time.Duration SAME_READ = java.time.Duration.ofMinutes(10);
    private static final int MAX_READS = 10_000;
    private final java.util.Map<String, Instant> reads = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Checks that the person may see this task, and records that they were shown its arguments, results and details
     * when {@code payloads} is true. A refusal is always recorded. A page reads a task again whenever something
     * changes, so the same person on the same task is recorded once in 10 minutes by each node.
     *
     * @param task from {@link Target#task(com.provenmap.kin.inbox.HumanTask, JsonNode)}
     */
    public CompletionStage<Void> openTask(Principal who, Target task, String subjectId, boolean payloads) {
        if (!who.may(ControlAction.VIEW_TASK, task)) return refuse(who, ControlAction.VIEW_TASK, task, null);
        if (payloads) {
            Instant now = Instant.now();
            if (reads.size() >= MAX_READS) reads.values().removeIf(at -> at.plus(SAME_READ).isBefore(now));
            if (reads.size() >= MAX_READS) reads.clear();
            Instant last = reads.get(who.id() + "|" + who.via() + "|" + task.id());
            if (last == null || last.plus(SAME_READ).isBefore(now)) {
                reads.put(who.id() + "|" + who.via() + "|" + task.id(), now);
                record(read(who, ControlAction.VIEW_TASK, task, subjectId == null ? null : "subject " + subjectId));
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    private static AuditEntry read(Principal who, ControlAction action, Target target, String detail) {
        return new AuditEntry(UUID.randomUUID().toString(), Instant.now(), who.id(), action.name(), target.kind(),
                target.id(), null, null, null, "DONE", detail, who.via(), target);
    }

    /** The parts of {@link Policy} keyed by agent type. */
    private static final List<String> POLICY_BY_AGENT = List.of("autonomy", "rules", "limits", "budgets", "tools",
            "skillSettings", "rollouts", "hooks");

    /**
     * The state recorded with a policy change, as this principal may see it: all of it when they may view the policy,
     * else each setting they could change or read by their scope. Anything not known to belong to an agent or workflow
     * is left out.
     */
    private static JsonNode policySeenBy(Principal who, JsonNode state) {
        if (state == null || who.may(ControlAction.VIEW, Target.policy())) return state;
        // A proposal holds only its own changes, and the entry is recorded against their target.
        if (state.has("changes")) return state;
        ObjectNode out = Json.object();
        if (state.has("version")) out.set("version", state.get("version"));
        for (String part : POLICY_BY_AGENT) keepSeen(who, state, part, Governance::agentTarget, out);
        keepSeen(who, state, "assignment", Governance::assignmentTarget, out);
        return out;
    }

    private static void keepSeen(Principal who, JsonNode policy, String part, Function<String, Target> targetOf,
                                 ObjectNode out) {
        ObjectNode kept = Json.object();
        policy.path(part).fieldNames().forEachRemaining(key -> {
            if (who.may(ControlAction.VIEW, targetOf.apply(key))) kept.set(key, policy.path(part).get(key));
        });
        if (!kept.isEmpty()) out.set(part, kept);
    }

    /** True when the principal may take this action on this target; for showing or hiding buttons. */
    public boolean may(Principal who, ControlAction action, Target target) {
        return who.may(action, target);
    }

    // ------------------------------------------------------------------------------------------------
    // Agents and sessions
    // ------------------------------------------------------------------------------------------------

    public CompletionStage<Outcome> pauseAgent(Principal who, String agentType, String reason) {
        return act(who, ControlAction.PAUSE_AGENT, Target.agent(agentType), reason,
                () -> agentStatus(agentType),
                () -> runtime.agents().pause(agentType, who.id(), reason).thenApply(st -> new Outcome(true,
                        agentType + " is paused", Json.toJson(st))));
    }

    public CompletionStage<Outcome> resumeAgent(Principal who, String agentType, String reason) {
        return act(who, ControlAction.RESUME_AGENT, Target.agent(agentType), reason,
                () -> agentStatus(agentType),
                () -> runtime.agents().resume(agentType, who.id()).thenApply(st -> new Outcome(true,
                        agentType + " is running", Json.toJson(st))));
    }

    /** Pauses every registered agent type, for example when something is going wrong across the board. */
    public CompletionStage<Outcome> pauseAllAgents(Principal who, String reason) {
        return act(who, ControlAction.PAUSE_ALL_AGENTS, new Target("agent", "*", null, null, null, null), reason,
                null, () -> all(runtime.registry().types().stream()
                        .map(t -> runtime.agents().pause(t, who.id(), reason).toCompletableFuture()).toList())
                        .thenApply(n -> Outcome.of(true, n + " agent types paused")));
    }

    public CompletionStage<Outcome> resumeAllAgents(Principal who, String reason) {
        return act(who, ControlAction.RESUME_ALL_AGENTS, new Target("agent", "*", null, null, null, null), reason,
                null, () -> all(runtime.registry().types().stream()
                        .map(t -> runtime.agents().resume(t, who.id()).toCompletableFuture()).toList())
                        .thenApply(n -> Outcome.of(true, n + " agent types resumed")));
    }

    /** New turns of the agent type use this registered version. */
    public CompletionStage<Outcome> rollbackAgent(Principal who, String agentType, String version, String reason) {
        return act(who, ControlAction.ROLLBACK_AGENT, Target.agent(agentType), reason,
                () -> agentStatus(agentType),
                () -> runtime.agents().rollback(agentType, version, who.id()).thenApply(st -> new Outcome(true,
                        agentType + " now runs version " + version, Json.toJson(st))));
    }

    public CompletionStage<Outcome> pauseSession(Principal who, String agentType, String sessionId, String reason) {
        return act(who, ControlAction.PAUSE_SESSION, Target.session(agentType, sessionId), reason, null, () -> {
            runtime.agents().pauseSession(agentType, sessionId, who.id());
            return done("Session " + sessionId + " pauses before its next model call");
        });
    }

    public CompletionStage<Outcome> resumeSession(Principal who, String agentType, String sessionId, String reason) {
        return act(who, ControlAction.RESUME_SESSION, Target.session(agentType, sessionId), reason, null, () -> {
            runtime.agents().resumeSession(agentType, sessionId, who.id());
            return done("Session " + sessionId + " resumes");
        });
    }

    public CompletionStage<Outcome> cancelTurn(Principal who, String agentType, String sessionId, String turnId,
                                               String reason) {
        return act(who, ControlAction.CANCEL_TURN, Target.turn(agentType, sessionId, turnId), reason, null, () -> {
            runtime.agents().cancel(agentType, sessionId, turnId, who.id(), reason);
            return done("Turn " + turnId + " is cancelled, with the agents it called");
        });
    }

    // ------------------------------------------------------------------------------------------------
    // Tasks and approvals
    // ------------------------------------------------------------------------------------------------

    /**
     * Decides an approval or task. An approver's amount limit is checked against the call's {@code amount} and, when
     * {@code edits} has one, against that too.
     */
    public CompletionStage<Outcome> decide(Principal who, String taskId, Decision.Kind kind, String note, JsonNode edits) {
        Decision d = switch (kind) {
            case APPROVE -> edits == null ? Decision.approve(who.id()) : Decision.edit(edits, who.id());
            case REJECT -> Decision.reject(note, who.id());
            default -> new Decision(kind, edits, note, who.id());
        };
        return taskTarget(taskId).thenApply(t -> t.withDecision(d.data(), d.kind() == Decision.Kind.EDIT_AND_APPROVE))
                .thenCompose(target -> act(who, ControlAction.DECIDE_TASK, target,
                note == null ? kind.name().toLowerCase() : note, () -> taskState(taskId),
                () -> runtime.tasks().decide(taskId, d).thenApply(r -> Outcome.of(r.accepted(), r.message()))));
    }

    public CompletionStage<Outcome> acceptTask(Principal who, String taskId) {
        return taskTarget(taskId).thenCompose(target -> act(who, ControlAction.ACCEPT_TASK, target, null,
                () -> taskState(taskId),
                () -> runtime.tasks().accept(taskId, who.id()).thenApply(r -> Outcome.of(r.accepted(), r.message()))));
    }

    public CompletionStage<Outcome> declineTask(Principal who, String taskId, String reason) {
        return taskTarget(taskId).thenCompose(target -> act(who, ControlAction.DECLINE_TASK, target, reason,
                () -> taskState(taskId),
                () -> runtime.tasks().decline(taskId, who.id(), reason).thenApply(r -> Outcome.of(r.accepted(), r.message()))));
    }

    public CompletionStage<Outcome> delegateTask(Principal who, String taskId, ParticipantId to, String reason) {
        return taskTarget(taskId).thenCompose(target -> act(who, ControlAction.DELEGATE_TASK, target, reason,
                () -> taskState(taskId),
                () -> runtime.tasks().delegate(taskId, who.id(), to).thenApply(r -> Outcome.of(r.accepted(), r.message()))));
    }

    /**
     * Moves an open task to another person, or back to a role's inbox when {@code to} is null. A workflow task given
     * to an agent or robot is moved with {@link #retryStep} instead.
     */
    public CompletionStage<Outcome> reassignTask(Principal who, String taskId, String role, ParticipantId to,
                                                 String reason) {
        return taskTarget(taskId).thenCompose(target -> act(who, ControlAction.REASSIGN_TASK, target, reason,
                () -> taskState(taskId), () -> runtime.tasks().reassign(taskId, role, to).thenCompose(r -> !r.accepted()
                        ? CompletableFuture.completedFuture(Outcome.of(false, r.message()))
                        : runtime.tasks().get(taskId).thenApply(after -> new Outcome(true, r.message(), Json.toJson(after))))));
    }

    // ------------------------------------------------------------------------------------------------
    // Workflows
    // ------------------------------------------------------------------------------------------------

    public CompletionStage<Outcome> cancelWorkflow(Principal who, String instanceId, String reason) {
        return instanceTarget(instanceId, null).thenCompose(target -> act(who, ControlAction.CANCEL_WORKFLOW, target,
                reason, () -> instanceStatus(instanceId),
                () -> runtime.workflows().cancel(instanceId, who.id(), reason)
                        .thenCompose(r -> instanceStatus(instanceId).thenApply(st -> new Outcome(r.accepted(),
                                r.accepted() ? "Instance " + instanceId + " is cancelled" : r.message(), st)))));
    }

    public CompletionStage<Outcome> retryStep(Principal who, String instanceId, String stepKey, String reason) {
        return instanceTarget(instanceId, stepKey).thenCompose(target -> act(who, ControlAction.RETRY_STEP, target,
                reason, () -> instanceStatus(instanceId),
                () -> runtime.workflows().retryStep(instanceId, stepKey, who.id(), reason)
                        .thenApply(r -> Outcome.of(r.accepted(), r.message()))));
    }

    /**
     * Finishes a step with {@code output}. The output is stored as the step's result, under the instance's data subject;
     * the audit entry has only its hash, so that erasing the subject leaves none of it behind.
     */
    public CompletionStage<Outcome> skipStep(Principal who, String instanceId, String stepKey, JsonNode output,
                                             String reason) {
        return instanceTarget(instanceId, stepKey).thenCompose(target -> act(who, ControlAction.SKIP_STEP, target,
                reason, () -> instanceStatus(instanceId),
                () -> runtime.workflows().skipStep(instanceId, stepKey, output, who.id(), reason)
                        .thenApply(r -> new Outcome(r.accepted(), r.message(), output)),
                o -> !o.done() ? null : Json.object().put("outputHash", Json.hash(output == null ? Json.object() : output))));
    }

    public CompletionStage<Outcome> publishWorkflow(Principal who, JsonNode spec, String reason) {
        String id = spec.path("id").asText("");
        return act(who, ControlAction.PUBLISH_WORKFLOW, Target.workflow(id), reason, null,
                () -> runtime.workflows().publish(spec, who.id()).thenApply(r -> new Outcome(r.published(),
                        r.published() ? id + " version " + r.version() + " is published"
                                : "The spec is not valid: " + String.join("; ", r.validation().errors()), Json.toJson(r))));
    }

    // ------------------------------------------------------------------------------------------------
    // Triggers and robots: kept in the policy, so a pause survives restarts and reaches every node
    // ------------------------------------------------------------------------------------------------

    public CompletionStage<Outcome> pauseTrigger(Principal who, String trigger, String reason) {
        return switchInPolicy(who, ControlAction.PAUSE_TRIGGER, Target.trigger(trigger), reason,
                new PolicyChange.PauseTrigger(trigger, true), "Trigger " + trigger + " is paused");
    }

    public CompletionStage<Outcome> resumeTrigger(Principal who, String trigger, String reason) {
        return switchInPolicy(who, ControlAction.RESUME_TRIGGER, Target.trigger(trigger), reason,
                new PolicyChange.PauseTrigger(trigger, false), "Trigger " + trigger + " runs again");
    }

    /** Starts a schedule trigger's workflow or turn now, outside its schedule. */
    public CompletionStage<Outcome> runTriggerNow(Principal who, String trigger, String reason) {
        return act(who, ControlAction.RUN_TRIGGER, Target.trigger(trigger), reason, null,
                () -> svc.triggers.runNow(trigger, who.id()).thenApply(x -> Outcome.of(true, "Trigger " + trigger + " ran")));
    }

    public CompletionStage<Outcome> pauseRobot(Principal who, String robotId, String reason) {
        return switchInPolicy(who, ControlAction.PAUSE_ROBOT, Target.robot(robotId), reason,
                new PolicyChange.PauseRobot(robotId, true), "Robot " + robotId + " gets no new tasks")
                .thenCompose(o -> tellRobot(o, robotId, true));
    }

    public CompletionStage<Outcome> resumeRobot(Principal who, String robotId, String reason) {
        return switchInPolicy(who, ControlAction.RESUME_ROBOT, Target.robot(robotId), reason,
                new PolicyChange.PauseRobot(robotId, false), "Robot " + robotId + " takes tasks again")
                .thenCompose(o -> tellRobot(o, robotId, false));
    }

    /**
     * After the policy change is accepted, has the robot's entity send PAUSE or RESUME to the robot. The policy
     * already keeps new tasks away; if the entity cannot be reached the outcome says so.
     */
    private CompletionStage<Outcome> tellRobot(Outcome o, String robotId, boolean pause) {
        if (!o.done()) return CompletableFuture.completedFuture(o);
        CompletionStage<Void> told = pause ? runtime.robots().pause(robotId) : runtime.robots().resume(robotId);
        return told.handle((ok, err) -> err == null ? o
                : new Outcome(true, o.message() + "; the robot's entity could not be told: " + err.getMessage(), o.after()));
    }

    private CompletionStage<Outcome> switchInPolicy(Principal who, ControlAction action, Target target, String reason,
                                                    PolicyChange change, String message) {
        return act(who, action, target, reason, () -> CompletableFuture.completedFuture(policyJson()),
                () -> changePolicyNow(List.of(change), -1, who, reason).thenApply(r -> new Outcome(r.accepted(),
                        r.accepted() ? message : r.message(), Json.toJson(r.policy()))));
    }

    // ------------------------------------------------------------------------------------------------
    // Policy
    // ------------------------------------------------------------------------------------------------

    /**
     * Applies policy changes as one new version. {@code expectedVersion} is the version the person saw; if the
     * policy has changed since, nothing is applied. Pass -1 to apply to whatever is current. Each change is checked
     * against the principal's scope: an agent-scoped policy admin may change only that agent's settings. The outcome's
     * {@code after} is the new policy, or for a scoped principal the settings in their scope.
     */
    public CompletionStage<Outcome> changePolicy(Principal who, List<PolicyChange> changes, long expectedVersion,
                                                 String reason) {
        if (changes.isEmpty()) return CompletableFuture.completedFuture(Outcome.of(false, "No changes"));
        for (PolicyChange c : changes) {
            Target t = targetOf(c);
            if (!who.may(ControlAction.CHANGE_POLICY, t)) {
                return refuse(who, ControlAction.CHANGE_POLICY, t, reason);
            }
        }
        String invalid = invalid(changes);
        if (invalid != null) return CompletableFuture.completedFuture(Outcome.of(false, invalid));
        Target recorded = targetOf(changes);
        return act(who, ControlAction.CHANGE_POLICY, recorded, reason,
                () -> CompletableFuture.completedFuture(policyJson()),
                () -> changePolicyNow(changes, expectedVersion, who, reason).thenApply(r -> new Outcome(r.accepted(),
                        r.accepted() ? (r.diff().isEmpty() ? "Nothing changed" : String.join("; ", r.diff())) : r.message(),
                        Json.toJson(r.policy()))))
                // The audit entry keeps the whole policy; the caller gets what they may see of it.
                .thenApply(o -> new Outcome(o.done(), o.message(), policySeenBy(who, o.after())));
    }

    /** Makes an earlier policy version current again, as a new version. Version 0 is the empty policy. */
    public CompletionStage<Outcome> revertPolicy(Principal who, long toVersion, long expectedVersion, String reason) {
        return act(who, ControlAction.REVERT_POLICY, Target.policy(), reason,
                () -> CompletableFuture.completedFuture(policyJson()),
                () -> policyEntity().<PolicyEntity.Result>ask(r -> new PolicyEntity.Revert(toVersion, expectedVersion,
                        who.id(), reason, r), svc.askTimeout).thenApply(r -> {
                    if (r.accepted()) ext.cache().put(r.policy());
                    return new Outcome(r.accepted(), r.accepted() ? "Policy version " + toVersion + " is in force again as version "
                            + r.policy().version() : r.message(), Json.toJson(r.policy()));
                }));
    }

    /**
     * {@link #revertPolicy}, held to a second person's review as the console does it: when going back to that version
     * gives agents more room, nothing is applied and the outcome's {@code after} is a proposal that waits for review.
     */
    public CompletionStage<Outcome> revertPolicyOrPropose(Principal who, long toVersion, long expectedVersion,
                                                          String reason) {
        boolean checks = who.may(ControlAction.REVERT_POLICY, Target.policy()) && reason != null && !reason.isBlank();
        // Refused, and recorded, in the one place that does it.
        if (!checks) return revertPolicy(who, toVersion, expectedVersion, reason);
        return policyEntity().<PolicyEntity.Versions>ask(r -> new PolicyEntity.GetVersion(toVersion, r), svc.askTimeout)
                .thenCompose(v -> {
                    // What is decided here holds for this version only; if the policy changes meanwhile, nothing applies.
                    long expected = expectedVersion >= 0 ? expectedVersion : v.current().version();
                    List<PolicyChange> changes = v.earlier() == null ? List.of() : Policy.changes(v.current(), v.earlier());
                    return expected == v.current().version() && changes.stream().anyMatch(c -> c.loosens(v.current()))
                            ? proposePolicy(who, changes, expected, "Back to version " + toVersion + ": " + reason, null, true)
                            : revertPolicy(who, toVersion, expected, reason);
                });
    }

    /**
     * What these changes would have done to the tool calls of the last {@code window}: for each agent type the
     * caller may see, how many calls the policy in force asks about and how many the changed policy would. Reads the
     * journals of up to {@code maxSessions} sessions; {@code knownSessions} adds session entity ids
     * ({@code agentType|sessionId}) a caller has seen, for journals that cannot list their ids.
     */
    public CompletionStage<PolicyPreview> preview(Principal who, List<PolicyChange> changes, java.time.Duration window,
                                                  java.util.Collection<String> knownSessions, int maxSessions) {
        require(who, ControlAction.VIEW, Target.policy());
        Policy now = ext.cache().current();
        Policy after = now;
        for (PolicyChange c : changes) after = c.apply(after);
        // Every agent type the caller may see, so each level's count is there for all of them, not only those changed.
        java.util.Set<String> types = new java.util.TreeSet<>();
        for (String t : svc.agents.types()) if (who.may(ControlAction.VIEW, Target.agent(t))) types.add(t);
        return PolicyPreview.of(svc, ext.approvals(), new com.provenmap.kin.replay.JournalReader(runtime.system()), now, after, types,
                Instant.now().minus(window), knownSessions, maxSessions);
    }

    /**
     * Proposes policy changes that wait for a second person's review ({@code needsReview}), for {@code applyAt}, or
     * both; with neither they apply at once. Each change is checked against the principal's scope, as for
     * {@link #changePolicy}. The outcome's {@code after} is the proposal.
     */
    public CompletionStage<Outcome> proposePolicy(Principal who, List<PolicyChange> changes, long expectedVersion,
                                                  String reason, Instant applyAt, boolean needsReview) {
        if (changes.isEmpty()) return CompletableFuture.completedFuture(Outcome.of(false, "No changes"));
        for (PolicyChange c : changes) {
            Target t = targetOf(c);
            if (!who.may(ControlAction.CHANGE_POLICY, t)) return refuse(who, ControlAction.CHANGE_POLICY, t, reason);
        }
        String invalid = invalid(changes);
        if (invalid != null) return CompletableFuture.completedFuture(Outcome.of(false, invalid));
        Target recorded = targetOf(changes);
        String id = "p-" + UUID.randomUUID().toString().substring(0, 8);
        return act(who, ControlAction.CHANGE_POLICY, recorded, reason,
                () -> CompletableFuture.completedFuture(policyJson()),
                () -> policyEntity().<PolicyEntity.ProposalReply>ask(r -> new PolicyEntity.Propose(id, changes, expectedVersion,
                        who.id(), reason, applyAt, needsReview, r), svc.askTimeout).thenApply(r -> new Outcome(r.accepted(), r.message(), r.proposal() == null ? null : Json.toJson(r.proposal()))));
    }

    /**
     * A second person approves or rejects a proposal. The reviewer must be allowed to make every change in it, and
     * cannot be the person who proposed it.
     */
    public CompletionStage<Outcome> reviewProposal(Principal who, String proposalId, boolean approve, String note) {
        return proposal(proposalId).thenCompose(p -> {
            if (p == null) return CompletableFuture.completedFuture(Outcome.of(false, "No proposal " + proposalId));
            for (PolicyChange c : p.changes()) {
                Target t = targetOf(c);
                if (!who.may(ControlAction.REVIEW_POLICY, t) || !who.may(ControlAction.CHANGE_POLICY, t)) {
                    return refuse(who, ControlAction.REVIEW_POLICY, t, note);
                }
            }
            if (!approve && (note == null || note.isBlank())) {
                throw new NotAllowedException("Say why you reject it", false);
            }
            return act(who, ControlAction.REVIEW_POLICY, targetOf(p.changes()), note,
                    () -> CompletableFuture.completedFuture(Json.toJson(p)),
                    () -> policyEntity().<PolicyEntity.ProposalReply>ask(r -> new PolicyEntity.Review(proposalId, who.id(),
                            approve, note, r), svc.askTimeout).thenApply(r -> new Outcome(r.accepted(), r.message(),
                            r.proposal() == null ? null : Json.toJson(r.proposal()))));
        });
    }

    /** Takes back a proposal that has not been applied: its proposer, or another policy admin with a reason. */
    public CompletionStage<Outcome> withdrawProposal(Principal who, String proposalId, String reason) {
        return proposal(proposalId).thenCompose(p -> {
            if (p == null) return CompletableFuture.completedFuture(Outcome.of(false, "No proposal " + proposalId));
            boolean own = p.by().equals(who.id());
            if (!own && (reason == null || reason.isBlank())) {
                throw new NotAllowedException("Say why you withdraw someone else's proposal", false);
            }
            for (PolicyChange c : p.changes()) {
                Target t = targetOf(c);
                if (!who.may(ControlAction.CHANGE_POLICY, t)) return refuse(who, ControlAction.CHANGE_POLICY, t, reason);
            }
            return act(who, ControlAction.REVIEW_POLICY, targetOf(p.changes()), reason == null ? "withdrawn" : reason,
                    () -> CompletableFuture.completedFuture(Json.toJson(p)),
                    () -> policyEntity().<PolicyEntity.ProposalReply>ask(r -> new PolicyEntity.Withdraw(proposalId, who.id(),
                            reason, r), svc.askTimeout).thenApply(r -> new Outcome(r.accepted(), r.message(),
                            r.proposal() == null ? null : Json.toJson(r.proposal()))));
        });
    }

    /**
     * Open proposals and the most recent closed ones, newest first. A scoped principal gets those about one agent or
     * workflow in their scope.
     */
    public CompletionStage<List<PolicyProposal>> proposals(Principal who) {
        if (!who.has(ConsoleRole.VIEWER)) throw new NotAllowedException(who.id() + " has no console role", true);
        return policyEntity().<PolicyEntity.Proposals>ask(PolicyEntity.GetProposals::new, svc.askTimeout).thenApply(r -> {
            List<PolicyProposal> out = new ArrayList<>(r.proposals());
            out.removeIf(p -> !who.may(ControlAction.VIEW, targetOf(p.changes())));
            java.util.Collections.reverse(out);
            return out;
        });
    }

    private CompletionStage<PolicyProposal> proposal(String id) {
        return policyEntity().<PolicyEntity.Proposals>ask(PolicyEntity.GetProposals::new, svc.askTimeout)
                .thenApply(r -> r.proposals().stream().filter(p -> p.id().equals(id)).findFirst().orElse(null));
    }

    /** True when any of these changes gives agents more room; the console asks for a second person's review. */
    public boolean loosens(List<PolicyChange> changes) {
        Policy p = ext.cache().current();
        return changes.stream().anyMatch(c -> c.loosens(p));
    }

    private CompletionStage<PolicyEntity.Result> changePolicyNow(List<PolicyChange> changes, long expected,
                                                                 Principal who, String reason) {
        return policyEntity().<PolicyEntity.Result>ask(r -> new PolicyEntity.Change(changes, expected, who.id(), reason, r),
                svc.askTimeout).thenApply(r -> {
            if (r.accepted()) ext.cache().put(r.policy());
            return r;
        });
    }

    /** Checks skill settings against their skill's schema and hook conditions for syntax; null when all are fine. */
    private String invalid(List<PolicyChange> changes) {
        List<String> problems = new ArrayList<>();
        for (PolicyChange c : changes) {
            if (c instanceof PolicyChange.SetSkillSettings s && s.settings() != null) {
                var skill = svc.skills.skill(s.skillId(), null).orElse(null);
                if (skill == null) {
                    problems.add("No skill named " + s.skillId());
                } else if (skill.settingsSchema() != null && !skill.settingsSchema().isEmpty()) {
                    com.fasterxml.jackson.databind.node.ObjectNode merged = skill.defaults();
                    if (s.settings().isObject()) merged.setAll((com.fasterxml.jackson.databind.node.ObjectNode) s.settings());
                    for (String e : com.provenmap.kin.json.SchemaValidator.validate(skill.settingsSchema(), merged)) {
                        problems.add(s.skillId() + ": " + e);
                    }
                }
            }
            if (c instanceof PolicyChange.SetHook h && h.hook() != null && h.hook().when() != null && !h.hook().when().isBlank()) {
                try {
                    svc.expressions.check(h.hook().when());
                } catch (RuntimeException e) {
                    problems.add("Hook " + h.hook().id() + ": " + e.getMessage());
                }
            }
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    /** The one target all these changes are about, or the policy itself when they are about more than one. */
    private static Target targetOf(List<PolicyChange> changes) {
        List<Target> targets = changes.stream().map(Governance::targetOf).distinct().toList();
        return targets.size() == 1 ? targets.get(0) : Target.policy();
    }

    private static Target targetOf(PolicyChange c) {
        String agent = switch (c) {
            case PolicyChange.SetAutonomy a -> a.agentType();
            case PolicyChange.SetRule r -> r.agentType();
            case PolicyChange.SetLimits l -> l.agentType();
            case PolicyChange.SetBudget b -> b.agentType();
            case PolicyChange.SetToolSwitch s -> s.agentType();
            case PolicyChange.SetSkillSettings s -> s.agentType();
            case PolicyChange.SetRollout r -> r.agentType();
            case PolicyChange.SetHook h -> h.agentType();
            case PolicyChange.RemoveHook h -> h.agentType();
            default -> null;
        };
        return c instanceof PolicyChange.SetAssignment a ? assignmentTarget(a.target()) : agentTarget(agent);
    }

    /** What a setting for this agent type is checked against; one for every agent belongs to the policy itself. */
    private static Target agentTarget(String agentType) {
        return agentType == null || Policy.ALL.equals(agentType) ? Target.policy() : Target.agent(agentType);
    }

    /** The same for an assignment, kept by workflow id, {@code workflowId/nodeId} or {@code *}. */
    private static Target assignmentTarget(String key) {
        String wf = key.contains("/") ? key.substring(0, key.indexOf('/')) : key;
        return Policy.ALL.equals(wf) ? Target.policy() : Target.workflow(wf);
    }

    // ------------------------------------------------------------------------------------------------
    // Data
    // ------------------------------------------------------------------------------------------------

    /** Erases every payload stored for a data subject. {@code confirmation} must repeat the subject id. */
    public CompletionStage<Outcome> erase(Principal who, String subjectId, String confirmation, String reason) {
        if (!subjectId.equals(confirmation)) {
            throw new NotAllowedException("Type the subject id " + subjectId + " to confirm the erasure", false);
        }
        return act(who, ControlAction.ERASE_SUBJECT, Target.subject(subjectId), reason, null,
                () -> runtime.erase(subjectId).thenApply(n -> new Outcome(true, n + " payloads erased for " + subjectId,
                        Json.object().put("erased", n))));
    }

    // ------------------------------------------------------------------------------------------------
    // Checking and recording
    // ------------------------------------------------------------------------------------------------

    private void require(Principal who, ControlAction action, Target target) {
        if (!who.may(action, target)) {
            throw new NotAllowedException(who.id() + " may not " + words(action) + " " + target.kind() + " " + target.id(), true);
        }
    }

    private CompletionStage<Outcome> act(Principal who, ControlAction action, Target target, String reason,
                                         Supplier<CompletionStage<JsonNode>> before,
                                         Supplier<CompletionStage<Outcome>> run) {
        return act(who, action, target, reason, before, run, Outcome::after);
    }

    /** @param after the state to record, when it is not what the caller gets */
    private CompletionStage<Outcome> act(Principal who, ControlAction action, Target target, String reason,
                                         Supplier<CompletionStage<JsonNode>> before,
                                         Supplier<CompletionStage<Outcome>> run, Function<Outcome, JsonNode> after) {
        if (action.needsReason() && (reason == null || reason.isBlank())) {
            return CompletableFuture.failedFuture(new NotAllowedException(
                    "A reason is required to " + words(action), false));
        }
        if (!who.may(action, target)) return refuse(who, action, target, reason);
        CompletionStage<JsonNode> b = before == null ? CompletableFuture.completedFuture(null)
                : before.get().exceptionally(e -> null);
        return b.thenCompose(beforeState -> {
            AuditEntry entry = new AuditEntry(UUID.randomUUID().toString(), Instant.now(), who.id(), action.name(),
                    target.kind(), target.id(), reason, beforeState, null, AuditEntry.STARTED, null, who.via(), target);
            // A stop does not wait for a second try or a log that hangs: its outcome is written again later anyway.
            CompletionStage<Void> start = action.stops()
                    ? write(entry, List.of()).toCompletableFuture().copy().orTimeout(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS)
                    : write(entry, START_RETRIES);
            return start.handle((v, err) -> {
                if (err == null) return new Started(entry, true);
                if (action.stops()) {
                    svc.system.log().warn("Going ahead with {} {} by {}, which the audit log does not have yet",
                            words(action), target.id(), who.id(), err);
                    return new Started(entry, false);
                }
                svc.system.log().error("Did not {} {}: the audit log could not be written", words(action), target.id(), err);
                throw new IllegalStateException("Nothing was done: the audit log could not be written. Try again.");
            });
        }).thenCompose(started -> {
            CompletionStage<Outcome> result;
            try {
                result = run.get();
            } catch (RuntimeException e) {
                result = CompletableFuture.failedFuture(e);
            }
            return result.handle((o, err) -> {
                Throwable cause = err instanceof java.util.concurrent.CompletionException ce && ce.getCause() != null
                        ? ce.getCause() : err;
                String outcome = cause != null ? "FAILED" : o.done() ? "DONE" : "NOT_DONE";
                String detail = cause != null ? cause.getMessage() : o.message();
                record(started.entry().ended(o == null ? null : after.apply(o), outcome, detail));
                if (cause != null) throw new java.util.concurrent.CompletionException(cause);
                return started.logged() || !o.done() ? o
                        : new Outcome(true, o.message() + ". The audit log could not be written yet; trying again", o.after());
            });
        });
    }

    /** @param logged false when a stop goes ahead without its first entry */
    private record Started(AuditEntry entry, boolean logged) {}

    private <T> CompletionStage<T> refuse(Principal who, ControlAction action, Target target, String reason) {
        String msg = who.id() + " may not " + words(action) + " " + target.kind() + " " + target.id();
        record(new AuditEntry(UUID.randomUUID().toString(), Instant.now(), who.id(), action.name(), target.kind(),
                target.id(), reason, null, null, "REFUSED", msg, who.via(), target));
        return CompletableFuture.failedFuture(new NotAllowedException(msg, true));
    }

    /** Waits before another try: short before an action, since a person waits for it, and longer after. */
    private static final List<java.time.Duration> START_RETRIES = List.of(java.time.Duration.ofMillis(200));
    /** How long a stop waits for the audit log before it goes ahead. */
    private static final java.time.Duration STOP_WAIT = java.time.Duration.ofSeconds(2);
    private static final List<java.time.Duration> END_RETRIES = List.of(java.time.Duration.ofMillis(200),
            java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(10), java.time.Duration.ofSeconds(60));

    private CompletionStage<Void> write(AuditEntry e, List<java.time.Duration> retries) {
        CompletionStage<Void> written;
        try {
            written = audit.record(e);
        } catch (RuntimeException err) {
            written = CompletableFuture.failedFuture(err);
        }
        if (retries.isEmpty()) return written;
        CompletableFuture<Void> out = new CompletableFuture<>();
        written.whenComplete((v, err) -> {
            if (err == null) out.complete(null);
            else svc.system.scheduler().scheduleOnce(retries.get(0), () -> write(e, retries.subList(1, retries.size()))
                    .whenComplete((v2, err2) -> {
                        if (err2 == null) out.complete(null);
                        else out.completeExceptionally(err2);
                    }), svc.system.executionContext());
        });
        return out;
    }

    private void record(AuditEntry e) {
        write(e, END_RETRIES).whenComplete((v, err) -> {
            if (err != null) {
                svc.system.log().error("Could not write audit entry {} ({} by {}, {})", e.id(), e.action(), e.by(),
                        e.outcome(), err);
            }
        });
        svc.activity.publish("audit", e.target() == null ? "" : e.target(), "ControlAction", Json.object()
                .put("action", e.action()).put("by", e.by()).put("outcome", e.outcome())
                .put("targetKind", e.targetKind()).put("reason", e.reason()));
    }

    private static String words(ControlAction a) {
        return a.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
    }

    private static CompletionStage<Outcome> done(String message) {
        return CompletableFuture.completedFuture(Outcome.of(true, message));
    }

    private static CompletionStage<Integer> all(List<? extends CompletableFuture<?>> fs) {
        return CompletableFuture.allOf(fs.toArray(CompletableFuture[]::new)).thenApply(v -> fs.size());
    }

    private org.apache.pekko.cluster.sharding.typed.javadsl.EntityRef<PolicyEntity.Command> policyEntity() {
        return svc.sharding().entityRefFor(PolicyEntity.TYPE_KEY, PolicyEntity.ID);
    }

    private JsonNode policyJson() {
        return Json.toJson(ext.cache().current());
    }

    private CompletionStage<JsonNode> agentStatus(String agentType) {
        return runtime.agents().status(agentType).thenApply(Json::toJson);
    }

    private CompletionStage<JsonNode> taskState(String taskId) {
        return runtime.tasks().get(taskId).thenApply(Json::toJson);
    }

    private CompletionStage<JsonNode> instanceStatus(String instanceId) {
        return runtime.workflows().status(instanceId).thenApply(Json::toJson);
    }

    /** The task's role and, when its details carry one, the amount it is about, for approver scopes. */
    private CompletionStage<Target> taskTarget(String taskId) {
        return runtime.tasks().get(taskId).thenCompose(st -> {
            if (st.task() == null) return CompletableFuture.completedFuture(Target.task(taskId, null, null));
            if (st.task().detailsRef() == null) return CompletableFuture.completedFuture(Target.task(st.task(), null));
            return svc.payloads.get(st.task().detailsRef()).exceptionally(e -> java.util.Optional.empty())
                    .thenApply(d -> Target.task(st.task(), d.orElse(null)));
        });
    }

    private CompletionStage<Target> instanceTarget(String instanceId, String stepKey) {
        return runtime.workflows().status(instanceId).thenApply(WorkflowStatus::workflowId)
                .exceptionally(e -> null)
                .thenApply(wf -> stepKey == null ? Target.instance(instanceId, wf) : Target.step(instanceId, wf, stepKey));
    }

    /** All control actions, for the console's role table. */
    public static List<ControlAction> actions() {
        return new ArrayList<>(List.of(ControlAction.values()));
    }
}
