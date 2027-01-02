package com.provenmap.kin;

import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.ConfigFactory;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.agent.internal.SessionEvent;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.governance.AuditEntry;
import com.provenmap.kin.governance.AuditQuery;
import com.provenmap.kin.governance.Autonomy;
import com.provenmap.kin.governance.ConsoleRole;
import com.provenmap.kin.governance.ControlAction;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.NotAllowedException;
import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.governance.PolicyChange;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.RoleGrant;
import com.provenmap.kin.governance.Rollout;
import com.provenmap.kin.governance.Scope;
import com.provenmap.kin.governance.Target;
import com.provenmap.kin.governance.ToolSwitch;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ModelException;
import com.provenmap.kin.model.ModelGateway;
import com.provenmap.kin.model.ModelRequest;
import com.provenmap.kin.model.ModelResponse;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.model.ToolSpec;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.payload.InMemoryPayloadStore;
import com.provenmap.kin.replay.Replay;
import com.provenmap.kin.skill.Skill;
import com.provenmap.kin.tool.Tool;
import com.provenmap.kin.tool.ToolDescriptor;
import com.provenmap.kin.tool.ToolInvocation;
import com.provenmap.kin.tool.ToolRegistry;
import com.provenmap.kin.trigger.Trigger;
import com.provenmap.kin.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.apache.pekko.persistence.testkit.javadsl.PersistenceTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static com.provenmap.kin.model.ScriptedModelGateway.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GovernanceTest {

    static ActorTestKit kit;
    static Kin runtime;
    static Governance gov;
    static PersistenceTestKit journal;
    static final Map<String, ModelGateway> models = new ConcurrentHashMap<>();
    static final List<JsonNode> refunds = new CopyOnWriteArrayList<>();

    static final Principal ADMIN = Principal.of("ada", RoleGrant.of(ConsoleRole.ADMIN));
    static final Principal VIEWER = Principal.of("vic", RoleGrant.of(ConsoleRole.VIEWER));
    static final Principal OPERATOR = Principal.of("ola", RoleGrant.of(ConsoleRole.OPERATOR));
    static final Principal AUTO_ADMIN = Principal.of("pat", RoleGrant.of(ConsoleRole.POLICY_ADMIN, Scope.agent("auto")));
    static final Principal SMALL_APPROVER = Principal.of("sam",
            RoleGrant.of(ConsoleRole.APPROVER, Scope.role("finance").upTo("100")));

    record Fn(String name, boolean readOnly) implements Tool {
        public ToolDescriptor descriptor() {
            return new ToolDescriptor(name, "Test tool " + name, Json.parse("{\"type\":\"object\"}"), null, readOnly, true, null);
        }

        public CompletionStage<JsonNode> invoke(ToolInvocation inv) {
            if (name.equals("refund")) refunds.add(inv.arguments());
            return CompletableFuture.completedFuture(Json.object().put("ok", name));
        }
    }

    /** Model calls that wait until the test answers them. */
    static final class Held {
        final List<ModelRequest> requests = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<ModelResponse>> calls = new CopyOnWriteArrayList<>();

        ModelGateway gateway() {
            return (req, l) -> {
                requests.add(req);
                CompletableFuture<ModelResponse> f = new CompletableFuture<>();
                calls.add(f);
                return f;
            };
        }
    }

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = PersistenceTestKit.create(kit.system());
        ModelGateway router = (req, listener) -> {
            ModelGateway g = models.get(req.model());
            if (g == null) return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.UNKNOWN_MODEL, req.model()));
            return g.call(req, listener);
        };
        Kin.Builder b = Kin.builder(kit.system())
                .extension(Governance.extension())
                .modelGateway(router)
                .payloadStore(new InMemoryPayloadStore())
                .tools(new ToolRegistry().register(new Fn("refund", false)).register(new Fn("lookup", true))
                        .register(new Fn("wipe", false)))
                .skill(Skill.builder("limits", "1").section("limits", "Limits", "Max {{settings.max}}.")
                        .setting("max", "number", 10).build())
                .trigger(Trigger.onEvent("gov-event").named("gov-event").startWorkflow("gov-wait")
                        .instanceId("'gov-' & key").build())
                .trigger(Trigger.every(Duration.ofDays(1)).named("gov-nightly").startWorkflow("gov-wait")
                        .instanceId("'nightly-' & ($exists(schedule.runBy) ? 'manual' : schedule.at)")
                        .missedRuns(Trigger.MissedRuns.SKIP).build());
        b.agent(def("auto").tool("refund").tool("lookup").tool("wipe", ApprovalRule.always("ops")).build());
        b.agent(def("switchy").tool("refund").tool("lookup").build());
        b.agent(def("budgeted").build());
        b.agent(def("auto-review").build());
        b.agent(AgentDefinition.builder("modeled", "1").systemPrompt("m", "1", "You are modeled.").model("blocked-m", "fb-m").build());
        b.agent(def("nofb").build());
        b.agent(def("skilled-gov").skill("limits").build());
        b.agent(AgentDefinition.builder("roller", "1").systemPrompt("roller", "1", "You are roller one.").model("roller").build());
        b.agent(AgentDefinition.builder("roller", "2").systemPrompt("roller", "2", "You are roller two.").model("roller").build());
        b.agent(def("stepper").build());
        b.agent(def("wirer").tool("refund", ApprovalRule.always("finance")).build());
        b.agent(def("payer").tool("refund", ApprovalRule.above("args.amount > 50", "finance")).build());
        runtime = b.start();
        gov = Governance.of(runtime);
        assertThat(await(runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"gov-wait","start":"wait","nodes":[
                  {"id":"wait","type":"event","event":"gov-never","correlation":"instance.id","next":"done"},
                  {"id":"done","type":"end"}]}"""), "test")).published()).isTrue();
        assertThat(await(runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"gov-wait-long","start":"wait","nodes":[
                  {"id":"wait","type":"event","event":"gov-never","correlation":"instance.id","next":"done"},
                  {"id":"done","type":"end"}]}"""), "test")).published()).isTrue();
        assertThat(await(runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"gov-steps","start":"a","nodes":[
                  {"id":"a","type":"agent","agent":"stepper","input":"'go'","next":"done"},
                  {"id":"done","type":"end"}]}"""), "test")).published()).isTrue();
    }

    static AgentDefinition.Builder def(String type) {
        return AgentDefinition.builder(type, "1").systemPrompt(type + "-prompt", "1", "You are the " + type + " agent.").model(type);
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static void script(String model, Function<ModelRequest, ModelResponse> f) {
        models.put(model, new ScriptedModelGateway(f));
    }

    static Governance.Outcome change(PolicyChange... changes) {
        return await(gov.changePolicy(ADMIN, List.of(changes), -1, "test"));
    }

    static NotAllowedException notAllowed(CompletionStage<?> stage) {
        try {
            stage.toCompletableFuture().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof NotAllowedException n) return n;
            throw e;
        }
        throw new AssertionError("Expected the action to be refused");
    }

    static List<AuditEntry> audit(AuditQuery q) {
        return await(gov.audit(ADMIN, q));
    }

    // ------------------------------------------------------------------------------------------------
    // Roles, reasons and the audit log
    // ------------------------------------------------------------------------------------------------

    @Test
    void everyRoleMayDoExactlyTheActionsItsRoleIncludes() {
        for (ConsoleRole role : ConsoleRole.values()) {
            Principal p = Principal.of("p-" + role, RoleGrant.of(role));
            for (ControlAction a : ControlAction.values()) {
                boolean expected = role == ConsoleRole.ADMIN || role == a.role() || a.role() == ConsoleRole.VIEWER;
                assertThat(p.may(a, Target.agent("x"))).as(role + " " + a).isEqualTo(expected);
            }
        }
        // Scopes narrow a role to one agent, workflow or role, and an amount.
        Principal scoped = Principal.of("s", RoleGrant.of(ConsoleRole.OPERATOR, Scope.workflow("returns")));
        assertThat(scoped.may(ControlAction.CANCEL_WORKFLOW, Target.instance("i-1", "returns"))).isTrue();
        assertThat(scoped.may(ControlAction.CANCEL_WORKFLOW, Target.instance("i-2", "billing"))).isFalse();
        assertThat(SMALL_APPROVER.may(ControlAction.DECIDE_TASK, Target.task("t", "finance", new java.math.BigDecimal("80")))).isTrue();
        assertThat(SMALL_APPROVER.may(ControlAction.DECIDE_TASK, Target.task("t", "finance", new java.math.BigDecimal("500")))).isFalse();
        assertThat(SMALL_APPROVER.may(ControlAction.DECIDE_TASK, Target.task("t", "ops", null))).isFalse();
    }

    @Test
    void aRefusedActionFailsAsForbiddenAndIsAudited() {
        NotAllowedException e = notAllowed(gov.pauseAgent(VIEWER, "auto", "trying"));
        assertThat(e.forbidden).isTrue();
        waitUntil(Duration.ofSeconds(5), () -> audit(AuditQuery.lastDays(1).by("vic").action("PAUSE_AGENT")).stream()
                .anyMatch(a -> a.outcome().equals("REFUSED")));
        assertThat(await(runtime.agents().status("auto")).paused()).isFalse();
    }

    @Test
    void actionsThatNeedAReasonAreRefusedWithoutOne() {
        NotAllowedException e = notAllowed(gov.cancelWorkflow(OPERATOR, "any", " "));
        assertThat(e.forbidden).isFalse();
        assertThat(e.getMessage()).contains("reason");
        assertThatThrownBy(() -> gov.erase(ADMIN, "subject-1", "subject-2", "request"))
                .isInstanceOf(NotAllowedException.class).hasMessageContaining("subject-1");
    }

    @Test
    void pauseAndResumeAreAuditedWithTheStateBeforeAndAfter() {
        Governance.Outcome o = await(gov.pauseAgent(OPERATOR, "budgeted", "spend spike"));
        assertThat(o.done()).isTrue();
        assertThat(await(runtime.agents().status("budgeted")).paused()).isTrue();
        await(gov.resumeAgent(OPERATOR, "budgeted", "looked into it"));
        waitUntil(Duration.ofSeconds(5), () -> audit(AuditQuery.lastDays(1).target("agent", "budgeted")).size() >= 2);
        AuditEntry pause = audit(AuditQuery.lastDays(1).action("PAUSE_AGENT").by("ola")).get(0);
        assertThat(pause.outcome()).isEqualTo("DONE");
        assertThat(pause.reason()).isEqualTo("spend spike");
        assertThat(pause.before().path("paused").asBoolean()).isFalse();
        assertThat(pause.after().path("paused").asBoolean()).isTrue();
        assertThat(audit(AuditQuery.lastDays(1).text("SPIKE"))).extracting(AuditEntry::id).contains(pause.id());
    }

    // ------------------------------------------------------------------------------------------------
    // The policy
    // ------------------------------------------------------------------------------------------------

    @Test
    void autonomyLevelsChangeWhichCallsAskAndARevertUndoesIt() {
        long before = gov.policy(ADMIN).version();
        change(new PolicyChange.SetAutonomy("auto", Autonomy.APPROVE));
        script("auto", r -> hasToolResult(r, "refund") ? reply(r, "refunded") : callTool(r, "", "refund", Map.of("amount", 5)));
        CompletionStage<TurnResult> f = runtime.agents().ask("auto", "au-1", "refund 5");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("operator")).isEmpty());
        PendingTask task = await(runtime.tasks().pending("operator")).get(0);
        assertThat(await(gov.decide(ADMIN, task.task().taskId(), Decision.Kind.APPROVE, null, null)).done()).isTrue();
        assertThat(await(f).text()).isEqualTo("refunded");

        // FULL: the declared always-ask rule of wipe no longer asks.
        change(new PolicyChange.SetAutonomy("auto", Autonomy.FULL));
        script("auto", r -> hasToolResult(r, "wipe") ? reply(r, "wiped") : callTool(r, "", "wipe", Map.of()));
        assertThat(await(runtime.agents().ask("auto", "au-2", "wipe it")).text()).isEqualTo("wiped");

        long current = gov.policy(ADMIN).version();
        assertThat(await(gov.revertPolicy(ADMIN, before, current, "back to normal")).done()).isTrue();
        assertThat(gov.policy(ADMIN).autonomyOf("auto")).isEqualTo(Autonomy.LIMITED);
        assertThat(gov.policy(ADMIN).version()).isEqualTo(current + 1);
        assertThat(await(gov.policyHistory(ADMIN, 1)).get(0).revertedTo()).isEqualTo(before);
    }

    @Test
    void aChangeMadeAgainstAnOldVersionIsRefused() {
        change(new PolicyChange.SetLimits("auto", Json.object().put("x", 1)));
        long v = gov.policy(ADMIN).version();
        change(new PolicyChange.SetLimits("auto", Json.object().put("x", 2)));
        Governance.Outcome o = await(gov.changePolicy(ADMIN, List.of(new PolicyChange.SetLimits("auto",
                Json.object().put("x", 3))), v, "stale"));
        assertThat(o.done()).isFalse();
        assertThat(o.message()).contains("changed since version " + v);
        assertThat(gov.policy(ADMIN).limitsOf("auto").path("x").asInt()).isEqualTo(2);
    }

    @Test
    void aScopedPolicyAdminChangesOnlyTheirAgent() {
        assertThat(await(gov.changePolicy(AUTO_ADMIN, List.of(new PolicyChange.SetLimits("auto",
                Json.object().put("refund", 70))), -1, "raise")).done()).isTrue();
        assertThat(notAllowed(gov.changePolicy(AUTO_ADMIN, List.of(new PolicyChange.SetLimits("switchy",
                Json.object().put("refund", 70))), -1, "raise")).forbidden).isTrue();
        assertThat(notAllowed(gov.changePolicy(AUTO_ADMIN, List.of(new PolicyChange.SetAutonomy("*",
                Autonomy.FULL)), -1, "everything")).forbidden).isTrue();
        assertThat(gov.loosens(List.of(new PolicyChange.SetAutonomy("auto", Autonomy.FULL)))).isTrue();
        assertThat(gov.loosens(List.of(new PolicyChange.SetAutonomy("auto", Autonomy.SUGGEST)))).isFalse();
    }

    @Test
    void aToolSwitchedOffIsHiddenAndRefusedAndOneSwitchedToAskAsks() {
        change(new PolicyChange.SetToolSwitch("switchy", "refund", ToolSwitch.OFF));
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("switchy", r -> {
            seen.add(r);
            return hasToolResult(r, "refund") ? reply(r, toolResult(r, "refund")) : callTool(r, "", "refund", Map.of());
        });
        TurnResult off = await(runtime.agents().ask("switchy", "sw-1", "refund"));
        assertThat(seen.get(0).tools()).extracting(ToolSpec::name).contains("lookup").doesNotContain("refund");
        assertThat(off.text()).contains("switched off by policy");

        change(new PolicyChange.SetToolSwitch("switchy", "refund", ToolSwitch.ASK));
        CompletionStage<TurnResult> f = runtime.agents().ask("switchy", "sw-2", "refund");
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("operator")).stream()
                .anyMatch(t -> t.task().source() != null && t.task().source().contains("switchy")));
        PendingTask t = await(runtime.tasks().pending("operator")).stream()
                .filter(x -> x.task().source().contains("switchy")).findFirst().orElseThrow();
        await(gov.decide(ADMIN, t.task().taskId(), Decision.Kind.APPROVE, null, null));
        assertThat(await(f).text()).contains("ok");
        change(new PolicyChange.SetToolSwitch("switchy", "refund", ToolSwitch.ON));
    }

    @Test
    void aBudgetSetInThePolicyReplacesTheDeclaredOne() {
        script("budgeted", r -> reply(r, "a fairly long answer that needs more than a handful of tokens"));
        assertThat(await(runtime.agents().ask("budgeted", "b-1", "hello")).completed()).isTrue();
        change(new PolicyChange.SetBudget("budgeted", Budget.unlimited().perCall(20, null)));
        TurnResult r = await(runtime.agents().ask("budgeted", "b-2", "hello"));
        assertThat(r.status()).isEqualTo(TurnResult.Status.FAILED);
        assertThat(r.failureKind()).isEqualTo("BUDGET");
        change(new PolicyChange.SetBudget("budgeted", null));
    }

    @Test
    void aBlockedModelSwitchesToTheFallbackOrRefusesTheTurn() {
        script("blocked-m", r -> reply(r, "from primary"));
        script("fb-m", r -> reply(r, "from fallback"));
        script("nofb", r -> reply(r, "answered"));
        change(new PolicyChange.BlockModel("blocked-m", true), new PolicyChange.BlockModel("nofb", true));
        assertThat(await(runtime.agents().ask("modeled", "m-1", "hi")).text()).isEqualTo("from fallback");
        TurnResult r = await(runtime.agents().ask("nofb", "n-1", "hi"));
        assertThat(r.failureKind()).isEqualTo("MODEL_BLOCKED");
        change(new PolicyChange.BlockModel("blocked-m", false), new PolicyChange.BlockModel("nofb", false));
        assertThat(await(runtime.agents().ask("modeled", "m-2", "hi")).text()).isEqualTo("from primary");
    }

    @Test
    void skillSettingsFromThePolicyReachTheNextTurn() {
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("skilled-gov", r -> {
            seen.add(r);
            return reply(r, "ok");
        });
        await(runtime.agents().ask("skilled-gov", "sk-1", "hi"));
        assertThat(seen.get(0).messages().get(0).content()).contains("Max 10.");
        change(new PolicyChange.SetSkillSettings("skilled-gov", "limits", Json.object().put("max", 99)));
        await(runtime.agents().ask("skilled-gov", "sk-2", "hi"));
        assertThat(seen.get(1).messages().get(0).content()).contains("Max 99.");
    }

    @Test
    void aRolloutSendsItsShareOfSessionsToTheNewVersion() {
        script("roller", r -> reply(r, r.messages().get(0).content()));
        await(gov.rollbackAgent(OPERATOR, "roller", "1", "stay on one"));
        assertThat(await(runtime.agents().ask("roller", "r-1", "hi")).text()).isEqualTo("You are roller one.");
        change(new PolicyChange.SetRollout("roller", new Rollout("2", 100)));
        assertThat(await(runtime.agents().ask("roller", "r-2", "hi")).text()).isEqualTo("You are roller two.");
        change(new PolicyChange.SetRollout("roller", new Rollout("2", 0)));
        assertThat(await(runtime.agents().ask("roller", "r-3", "hi")).text()).isEqualTo("You are roller one.");
        // Half the sessions: the same session always lands on the same side.
        Rollout half = new Rollout("2", 50);
        long covered = java.util.stream.IntStream.range(0, 1000).filter(i -> half.covers("s-" + i)).count();
        assertThat(covered).isBetween(400L, 600L);
        assertThat(half.covers("s-7")).isEqualTo(half.covers("s-7"));
    }

    // ------------------------------------------------------------------------------------------------
    // Workflows, tasks, triggers and robots
    // ------------------------------------------------------------------------------------------------

    static String stepKey(String instanceId, String nodeId) {
        return await(runtime.workflows().status(instanceId)).active().stream()
                .filter(p -> p.nodeId().equals(nodeId)).findFirst().orElseThrow().stepKey();
    }

    @Test
    void anOperatorRetriesAStuckStepThenSkipsIt() {
        Held held = new Held();
        models.put("stepper", held.gateway());
        await(runtime.workflows().start("gov-steps", "steps-1", Json.object(), com.provenmap.kin.workflow.StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> held.calls.size() == 1);
        String key = stepKey("steps-1", "a");
        Governance.Outcome retried = await(gov.retryStep(OPERATOR, "steps-1", key, "the model hangs"));
        assertThat(retried.done()).as(retried.message()).isTrue();
        waitUntil(Duration.ofSeconds(5), () -> held.calls.size() == 2);
        // The first attempt's turn was cancelled.
        waitUntil(Duration.ofSeconds(5), () -> journal.persistedInStorage(Replay.PersistenceIds.session("stepper", "steps-1"))
                .stream().anyMatch(e -> e instanceof SessionEvent.TurnCancelled));

        Governance.Outcome skipped = await(gov.skipStep(OPERATOR, "steps-1", stepKey("steps-1", "a"),
                Json.object().put("text", "done by hand"), "did it myself"));
        assertThat(skipped.done()).as(skipped.message()).isTrue();
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().status("steps-1")).status() == WorkflowStatus.Status.COMPLETED);
        AuditEntry entry = audit(AuditQuery.lastDays(1).action("SKIP_STEP").text("did it myself")).get(0);
        assertThat(entry.outcome()).isEqualTo("DONE");
        // The output is the step's result, in the payload store, where erasing the subject reaches it.
        assertThat(skipped.after().path("text").asText()).isEqualTo("done by hand");
        assertThat(entry.after()).isEqualTo(Json.object().put("outputHash", Json.hash(Json.object().put("text", "done by hand"))));
        assertThat(journal.persistedInStorage("kin-audit|" + java.time.LocalDate.now(java.time.ZoneOffset.UTC)).toString())
                .doesNotContain("done by hand");
    }

    @Test
    void cancellingAWorkflowCancelsTheAgentTurnItIsWaitingFor() {
        Held held = new Held();
        models.put("stepper", held.gateway());
        await(runtime.workflows().start("gov-steps", "steps-2", Json.object(), com.provenmap.kin.workflow.StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> held.calls.size() == 1);
        assertThat(await(gov.cancelWorkflow(OPERATOR, "steps-2", "customer withdrew")).done()).isTrue();
        assertThat(await(runtime.workflows().status("steps-2")).status()).isEqualTo(WorkflowStatus.Status.CANCELLED);
        waitUntil(Duration.ofSeconds(5), () -> journal.persistedInStorage(Replay.PersistenceIds.session("stepper", "steps-2"))
                .stream().anyMatch(e -> e instanceof SessionEvent.TurnCancelled));
    }

    @Test
    void aPausedTriggerStartsNothingAndRunNowStillWorks() throws Exception {
        await(gov.pauseTrigger(OPERATOR, "gov-event", "noisy upstream"));
        await(runtime.workflows().publishEvent("gov-event", "K1", Json.object()));
        Thread.sleep(300);
        assertThat(await(runtime.workflows().status("gov-K1")).status()).isEqualTo(WorkflowStatus.Status.NOT_STARTED);
        await(gov.resumeTrigger(OPERATOR, "gov-event", "fixed"));
        await(runtime.workflows().publishEvent("gov-event", "K2", Json.object()));
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().status("gov-K2")).status() == WorkflowStatus.Status.RUNNING);

        await(gov.pauseTrigger(OPERATOR, "gov-nightly", "maintenance"));
        assertThat(await(gov.runTriggerNow(OPERATOR, "gov-nightly", "one extra run")).done()).isTrue();
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().status("nightly-manual")).status() == WorkflowStatus.Status.RUNNING);
        assertThat(notAllowed(gov.runTriggerNow(VIEWER, "gov-nightly", "x")).forbidden).isTrue();
    }

    @Test
    void aPausedRobotGetsNoNewTasks() {
        await(gov.pauseRobot(OPERATOR, "R-7", "bumper fault"));
        assertThat(runtime.services().assigner.paused.test(ParticipantId.robot("R-7"))).isTrue();
        assertThat(runtime.services().assigner.paused.test(ParticipantId.robot("R-8"))).isFalse();
        await(gov.resumeRobot(OPERATOR, "R-7", "fixed"));
        assertThat(runtime.services().assigner.paused.test(ParticipantId.robot("R-7"))).isFalse();
    }

    @Test
    void anApproverIsLimitedToTheirAmountAndAReassignedTaskGoesToItsNewHolder() {
        script("payer", r -> hasToolResult(r, "refund") ? reply(r, "paid") : callTool(r, "", "refund", Map.of("amount", 500)));
        CompletionStage<TurnResult> f = runtime.agents().ask("payer", "pay-1", "refund 500");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("finance")).isEmpty());
        String taskId = await(runtime.tasks().pending("finance")).get(0).task().taskId();
        assertThat(notAllowed(gov.decide(SMALL_APPROVER, taskId, Decision.Kind.APPROVE, null, null)).forbidden).isTrue();

        Governance.Outcome moved = await(gov.reassignTask(OPERATOR, taskId, null, ParticipantId.person("p-9"), "Sam is out"));
        assertThat(moved.done()).as(moved.message()).isTrue();
        assertThat(await(runtime.tasks().get(taskId)).task().assignee()).isEqualTo(ParticipantId.person("p-9"));
        // Only the new holder can decide it now.
        assertThat(await(gov.decide(ADMIN, taskId, Decision.Kind.APPROVE, null, null)).done()).isFalse();
        Principal p9 = Principal.of("p-9", RoleGrant.of(ConsoleRole.APPROVER));
        assertThat(await(gov.decide(p9, taskId, Decision.Kind.APPROVE, null, null)).done()).isTrue();
        assertThat(await(f).text()).isEqualTo("paid");
    }

    /** Opens an approval for a refund with these arguments; the amount is not always a number. */
    static String approvalFor(String session, Map<String, Object> args) {
        script("wirer", r -> hasToolResult(r, "refund") ? reply(r, "paid") : callTool(r, "", "refund", args));
        runtime.agents().ask("wirer", session, "refund");
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("finance")).stream()
                .anyMatch(t -> t.task().source().contains(session)));
        return await(runtime.tasks().pending("finance")).stream().filter(t -> t.task().source().contains(session))
                .findFirst().orElseThrow().task().taskId();
    }

    @Test
    void anApproverCannotGoPastTheirLimitByEditingTheRequest() {
        String taskId = approvalFor("wire-edit", Map.of("amount", 80, "order", "E-1"));
        int before = refunds.size();
        for (String edits : List.of("{\"amount\":5000}", "{\"amount\":\"5000\"}", "{\"amount\":\"5,000\"}", "{\"amount\":[5000]}",
                // Leaving it out may mean "all of it" to the tool, and another amount elsewhere does not stand in for it.
                "{\"order\":\"E-1\"}", "{\"amount\":5000,\"args\":{\"amount\":1}}", "{\"amount\":\"1e999999999\"}")) {
            assertThat(notAllowed(gov.decide(SMALL_APPROVER, taskId, Decision.Kind.APPROVE, null, Json.parse(edits))).forbidden)
                    .as(edits).isTrue();
            assertThat(notAllowed(gov.decide(SMALL_APPROVER, taskId, Decision.Kind.EDIT_AND_APPROVE, null, Json.parse(edits)))
                    .forbidden).as(edits).isTrue();
        }
        assertThat(refunds).hasSize(before);
        // Within the limit an edit still works.
        assertThat(await(gov.decide(SMALL_APPROVER, taskId, Decision.Kind.APPROVE, null, Json.parse("{\"amount\":60}"))).done()).isTrue();
        waitUntil(Duration.ofSeconds(5), () -> refunds.size() == before + 1);
        assertThat(refunds.get(before).path("amount").asInt()).isEqualTo(60);
    }

    @Test
    void anAmountSentAsTextCountsAndOneThatCannotBeReadIsNotWithinALimit() {
        String text = approvalFor("wire-text", Map.of("amount", "500"));
        assertThat(notAllowed(gov.decide(SMALL_APPROVER, text, Decision.Kind.APPROVE, null, null)).forbidden).isTrue();
        String words = approvalFor("wire-words", Map.of("amount", "500 EUR"));
        assertThat(notAllowed(gov.decide(SMALL_APPROVER, words, Decision.Kind.APPROVE, null, null)).forbidden).isTrue();
        // Without a limit both can be decided, and so can one within it.
        assertThat(await(gov.decide(ADMIN, text, Decision.Kind.REJECT, "test over", null)).done()).isTrue();
        assertThat(await(gov.decide(ADMIN, words, Decision.Kind.REJECT, "test over", null)).done()).isTrue();
        String small = approvalFor("wire-small", Map.of("amount", " 99.50 "));
        assertThat(await(gov.decide(SMALL_APPROVER, small, Decision.Kind.APPROVE, null, null)).done()).isTrue();
        String none = approvalFor("wire-none", Map.of("order", "N-1"));
        assertThat(await(gov.decide(SMALL_APPROVER, none, Decision.Kind.APPROVE, null, null)).done()).isTrue();
    }

    @Test
    void goingBackToAPolicyThatGivesMoreRoomWaitsForASecondPerson() {
        Principal pam = Principal.of("pam", RoleGrant.of(ConsoleRole.POLICY_ADMIN));
        long base = gov.policyInForce().version();
        // One of each kind of setting, so that going back has to undo them all.
        change(new PolicyChange.SetAutonomy("switchy", Autonomy.SUGGEST),
                new PolicyChange.SetRule("switchy", "refund", ApprovalRule.always("finance")),
                new PolicyChange.SetLimits("switchy", Json.object().put("n", 1)),
                new PolicyChange.SetBudget("switchy", Budget.unlimited().perCall(20, null)),
                new PolicyChange.SetToolSwitch("switchy", "lookup", ToolSwitch.OFF),
                new PolicyChange.BlockModel("revert-model", true),
                new PolicyChange.SetAssignment("revert-flow", List.of("person")),
                new PolicyChange.SetSkillSettings("skilled-gov", "limits", Json.object().put("max", 3)),
                new PolicyChange.SetRollout("roller", new Rollout("2", 10)),
                new PolicyChange.PauseTrigger("gov-nightly", true),
                new PolicyChange.PauseRobot("R-9", true),
                new PolicyChange.SetApprover("finance"));
        Policy tight = gov.policyInForce();

        Governance.Outcome o = await(gov.revertPolicyOrPropose(pam, base, tight.version(), "too strict"));
        assertThat(o.after().path("status").asText()).as(o.message()).isEqualTo("WAITING_REVIEW");
        assertThat(gov.policyInForce()).isEqualTo(tight);
        String id = o.after().path("id").asText();
        assertThat(await(gov.reviewProposal(pam, id, true, null)).done()).isFalse();
        assertThat(await(gov.reviewProposal(ADMIN, id, true, "fine")).done()).isTrue();
        waitUntil(Duration.ofSeconds(5), () -> gov.policyInForce().version() == tight.version() + 1);
        await(gov.policyHistory(ADMIN, 100)).stream().filter(v -> v.version() == base).findFirst()
                .ifPresent(v -> assertThat(Policy.diff(v.policy(), gov.policyInForce())).isEmpty());

        // Going back to the stricter one needs nobody else.
        Governance.Outcome strict = await(gov.revertPolicyOrPropose(pam, tight.version(), -1, "stricter again"));
        assertThat(strict.done()).as(strict.message()).isTrue();
        assertThat(Policy.diff(tight, gov.policyInForce())).isEmpty();
        assertThat(await(gov.policyHistory(ADMIN, 1)).get(0).revertedTo()).isEqualTo(tight.version());

        // Refused as before: no such version, an old expected version, no role, no reason.
        assertThat(await(gov.revertPolicyOrPropose(pam, 99_999, -1, "x")).message()).contains("no policy version");
        assertThat(await(gov.revertPolicyOrPropose(pam, base, base, "x")).message()).contains("changed since");
        assertThat(notAllowed(gov.revertPolicyOrPropose(AUTO_ADMIN, base, -1, "x")).forbidden).isTrue();
        assertThat(notAllowed(gov.revertPolicyOrPropose(pam, base, -1, " ")).forbidden).isFalse();
        assertThat(await(gov.revertPolicy(ADMIN, base, -1, "test over")).done()).isTrue();
    }

    /** The targets of the audit entries {@code who} can see, among those written with {@code reason}. */
    static List<String> auditTargets(Principal who, String reason) {
        return await(gov.audit(who, AuditQuery.lastDays(1).text(reason))).stream().map(AuditEntry::target).toList();
    }

    @Test
    void anAgentScopeShowsTheAuditEntriesOfThatAgentAndNoOther() {
        Principal scoped = Principal.of("eve", RoleGrant.of(ConsoleRole.VIEWER, Scope.agent("auto")));
        String why = "audit-scope-agent";
        await(gov.pauseAgent(OPERATOR, "auto", why));
        await(gov.resumeAgent(OPERATOR, "auto", why));
        await(gov.pauseSession(OPERATOR, "auto", "s-1", why));
        // Another agent whose name contains this one's, and targets of other kinds with the name in their id.
        await(gov.pauseAgent(OPERATOR, "auto-review", why));
        await(gov.resumeAgent(OPERATOR, "auto-review", why));
        await(gov.pauseSession(OPERATOR, "auto-review", "s-1", why));
        await(gov.pauseSession(OPERATOR, "switchy", "auto", why));
        await(gov.pauseRobot(OPERATOR, "auto", why));
        await(gov.resumeRobot(OPERATOR, "auto", why));
        waitUntil(Duration.ofSeconds(5), () -> auditTargets(ADMIN, why).size() == 9);

        assertThat(auditTargets(scoped, why)).containsExactlyInAnyOrder("auto", "auto", "auto/s-1");
    }

    @Test
    void anEntryRecordedWithoutItsScopeIsShownOnlyWhenItsTargetNamesIt() {
        String why = "audit-scope-old";
        int n = 0;
        for (String[] t : List.of(new String[] {"agent", "auto"}, new String[] {"agent", "auto-review"},
                new String[] {"session", "auto/s-9"}, new String[] {"session", "auto-review/s-9"},
                new String[] {"workflow", "gov-wait"}, new String[] {"workflow", "gov-wait-long"},
                new String[] {"instance", "gov-wait"}, new String[] {"task", "auto"})) {
            await(gov.auditLog().record(new AuditEntry("old-" + n++, java.time.Instant.now(), "ola", "X", t[0], t[1], why,
                    null, null, "DONE", null)));
        }
        assertThat(auditTargets(ADMIN, why)).hasSize(8);
        assertThat(auditTargets(Principal.of("eve", RoleGrant.of(ConsoleRole.VIEWER, Scope.agent("auto"))), why))
                .containsExactlyInAnyOrder("auto", "auto/s-9");
        assertThat(await(gov.audit(Principal.of("wes", RoleGrant.of(ConsoleRole.VIEWER, Scope.workflow("gov-wait"))),
                AuditQuery.lastDays(1).text(why)))).extracting(AuditEntry::targetKind).containsExactly("workflow");
    }

    @Test
    void theLimitCountsTheEntriesAScopedReaderMaySee() {
        String why = "audit-limit";
        java.time.Instant t = java.time.Instant.now().minusSeconds(60);
        // Three for this agent, then five newer ones for another.
        for (int i = 0; i < 8; i++) {
            await(gov.auditLog().record(new AuditEntry("limit-" + i, t.plusSeconds(i), "ola", "PAUSE_AGENT", "agent",
                    i < 3 ? "auto" : "switchy", why, null, null, "DONE", null)));
        }
        AuditQuery two = new AuditQuery(t.minusSeconds(1), null, null, null, null, null, why, 2);
        Principal scoped = Principal.of("eve", RoleGrant.of(ConsoleRole.VIEWER, Scope.agent("auto")));
        assertThat(await(gov.audit(scoped, two))).extracting(AuditEntry::id).containsExactly("limit-2", "limit-1");
        assertThat(audit(two)).extracting(AuditEntry::id).containsExactly("limit-7", "limit-6");
    }

    @Test
    void aScopedPolicyAdminSeesWithdrawsAndReviewsProposalsForTheirAgent() {
        Principal pia = Principal.of("pia", RoleGrant.of(ConsoleRole.POLICY_ADMIN, Scope.agent("auto-review")));
        Principal pam = Principal.of("pam", RoleGrant.of(ConsoleRole.POLICY_ADMIN, Scope.agent("auto-review")));
        List<PolicyChange> raise = List.of(new PolicyChange.SetLimits("auto-review", Json.object().put("n", 1)));
        String first = await(gov.proposePolicy(pia, raise, -1, "first", null, true)).after().path("id").asText();
        String second = await(gov.proposePolicy(pia, raise, -1, "second", null, true)).after().path("id").asText();
        String other = await(gov.proposePolicy(ADMIN, List.of(new PolicyChange.SetLimits("switchy",
                Json.object().put("n", 1))), -1, "other", null, true)).after().path("id").asText();
        String all = await(gov.proposePolicy(ADMIN, List.of(new PolicyChange.SetLimits("*",
                Json.object().put("n", 1))), -1, "all", null, true)).after().path("id").asText();

        assertThat(await(gov.proposals(pia))).extracting(p -> p.id()).contains(first, second).doesNotContain(other, all);
        assertThat(await(gov.proposals(ADMIN))).extracting(p -> p.id()).contains(first, second, other, all);
        assertThat(await(gov.proposals(AUTO_ADMIN))).extracting(p -> p.id()).doesNotContain(first, second, other, all);

        assertThat(await(gov.withdrawProposal(pia, first, null)).done()).isTrue();
        // Still nobody reviews their own, and another agent's admin can do nothing with it.
        assertThat(await(gov.reviewProposal(pia, second, true, null)).done()).isFalse();
        assertThat(notAllowed(gov.reviewProposal(AUTO_ADMIN, second, true, null)).forbidden).isTrue();
        assertThat(notAllowed(gov.withdrawProposal(AUTO_ADMIN, second, "not mine")).forbidden).isTrue();
        assertThat(notAllowed(gov.reviewProposal(pia, other, true, null)).forbidden).isTrue();
        assertThat(notAllowed(gov.reviewProposal(pia, all, true, null)).forbidden).isTrue();
        assertThat(await(gov.reviewProposal(pam, second, true, "fine")).done()).isTrue();
        assertThat(gov.policyInForce().limitsOf("auto-review").path("n").asInt()).isEqualTo(1);

        await(gov.withdrawProposal(ADMIN, other, "test over"));
        await(gov.withdrawProposal(ADMIN, all, "test over"));
        change(new PolicyChange.SetLimits("auto-review", null));
    }

    @Test
    void aScopedReaderSeesOnlyTheirPartOfThePolicyInAPolicyChange() {
        Principal agentReader = Principal.of("eve", RoleGrant.of(ConsoleRole.VIEWER, Scope.agent("auto-review")));
        Principal flowReader = Principal.of("wes", RoleGrant.of(ConsoleRole.VIEWER, Scope.workflow("gov-wait")));
        Principal agentAdmin = Principal.of("pia", RoleGrant.of(ConsoleRole.POLICY_ADMIN, Scope.agent("auto-review")));
        assertThat(agentReader.may(ControlAction.VIEW, Target.policy())).isFalse();
        // Settings of another agent, of every agent, of another workflow, and ones that belong to no agent.
        change(new PolicyChange.SetLimits("switchy", Json.object().put("other-agent", 1)),
                new PolicyChange.SetLimits("*", Json.object().put("every-agent", 1)),
                new PolicyChange.SetAssignment("gov-wait-long", List.of("person")),
                new PolicyChange.BlockModel("hidden-model", true));
        String why = "audit-policy-part";
        List<PolicyChange> mine = List.of(new PolicyChange.SetLimits("auto-review", Json.object().put("mine", 7)));

        Governance.Outcome done = await(gov.changePolicy(agentAdmin, mine, -1, why));
        assertThat(done.after().path("limits")).isEqualTo(Json.parse("{\"auto-review\":{\"mine\":7}}"));
        assertThat(Json.write(done.after())).doesNotContain("other-agent", "every-agent", "gov-wait-long", "hidden-model");
        Governance.Outcome proposed = await(gov.proposePolicy(agentAdmin, List.of(new PolicyChange.SetLimits("auto-review",
                Json.object().put("mine", 8))), -1, why, null, true));
        await(gov.changePolicy(ADMIN, List.of(new PolicyChange.SetAssignment("gov-wait/wait", List.of("person"))), -1, why));
        waitUntil(Duration.ofSeconds(5), () -> auditTargets(ADMIN, why).size() == 3);

        List<AuditEntry> seen = await(gov.audit(agentReader, AuditQuery.lastDays(1).text(why)));
        assertThat(seen).hasSize(2);
        assertThat(Json.write(Json.toJson(seen))).doesNotContain("other-agent", "every-agent", "gov-wait", "hidden-model");
        AuditEntry proposal = seen.get(0), changed = seen.get(1);
        assertThat(changed.before().has("limits")).isFalse();
        assertThat(changed.after().path("limits").path("auto-review").path("mine").asInt()).isEqualTo(7);
        assertThat(changed.detail()).contains("limits.auto-review.mine");
        assertThat(proposal.before().path("limits").path("auto-review").path("mine").asInt()).isEqualTo(7);
        assertThat(proposal.after().path("changes").get(0).path("limits").path("mine").asInt()).isEqualTo(8);

        List<AuditEntry> flow = await(gov.audit(flowReader, AuditQuery.lastDays(1).text(why)));
        assertThat(flow).hasSize(1);
        assertThat(Json.write(Json.toJson(flow))).doesNotContain("other-agent", "every-agent", "gov-wait-long", "hidden-model", "auto-review");
        assertThat(flow.get(0).after().path("assignment").path("gov-wait/wait")).hasSize(1);

        // Without a scope the whole policy is there, before and after.
        for (AuditEntry e : audit(AuditQuery.lastDays(1).text(why))) {
            assertThat(Json.write(e.before())).contains("other-agent", "every-agent", "gov-wait-long", "hidden-model");
        }
        await(gov.withdrawProposal(ADMIN, proposed.after().path("id").asText(), "test over"));
        change(new PolicyChange.SetLimits("switchy", null), new PolicyChange.SetLimits("*", null),
                new PolicyChange.SetLimits("auto-review", null), new PolicyChange.SetAssignment("gov-wait-long", null),
                new PolicyChange.SetAssignment("gov-wait/wait", null), new PolicyChange.BlockModel("hidden-model", false));
    }

    @Test
    void aWorkflowScopeShowsTheAuditEntriesOfItsInstancesAndNoOther() {
        Principal scoped = Principal.of("wes", RoleGrant.of(ConsoleRole.VIEWER, Scope.workflow("gov-wait")));
        String why = "audit-scope-workflow";
        var opts = com.provenmap.kin.workflow.StartOptions.defaults();
        // Instance ids say nothing about the workflow, so the entry has to carry it.
        await(runtime.workflows().start("gov-wait", "as-1", Json.object(), opts));
        await(runtime.workflows().start("gov-wait-long", "as-2", Json.object(), opts));
        await(runtime.workflows().start("gov-wait-long", "gov-wait", Json.object(), opts));
        for (String id : List.of("as-1", "as-2", "gov-wait")) await(gov.cancelWorkflow(OPERATOR, id, why));
        waitUntil(Duration.ofSeconds(5), () -> auditTargets(ADMIN, why).size() == 3);

        assertThat(auditTargets(scoped, why)).containsExactly("as-1");
    }

    @Test
    void aRoleScopeShowsTheAuditEntriesOfItsTasksUpToItsAmount() {
        script("payer", r -> hasToolResult(r, "refund") ? reply(r, "paid") : callTool(r, "", "refund",
                Map.of("amount", Integer.parseInt(lastUserText(r)))));
        String why = "audit-scope-role";
        for (String amount : List.of("80", "500")) {
            CompletionStage<TurnResult> f = runtime.agents().ask("payer", "aud-" + amount, amount);
            waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("finance")).stream()
                    .anyMatch(t -> t.task().source().contains("aud-" + amount)));
            String taskId = await(runtime.tasks().pending("finance")).stream()
                    .filter(t -> t.task().source().contains("aud-" + amount)).findFirst().orElseThrow().task().taskId();
            await(gov.decide(ADMIN, taskId, Decision.Kind.REJECT, why, null));
            await(f);
        }
        waitUntil(Duration.ofSeconds(5), () -> auditTargets(ADMIN, why).size() == 2);

        assertThat(auditTargets(SMALL_APPROVER, why)).singleElement().asString().contains("aud-80");
        assertThat(auditTargets(Principal.of("fin", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("finance"))), why)).hasSize(2);
        assertThat(auditTargets(Principal.of("oli", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("fin"))), why)).isEmpty();
    }

    // ------------------------------------------------------------------------------------------------
    // A cluster
    // ------------------------------------------------------------------------------------------------

    @Test
    void aPolicyChangeReachesEveryNodeOfAThreeNodeCluster() {
        var config = ConfigFactory.parseString("""
                pekko.cluster.min-nr-of-members = 1
                pekko.actor.testkit.typed.system-shutdown-default = 30s
                pekko.actor.testkit.typed.throw-on-shutdown-timeout = off
                """).withFallback(TestSupport.config());
        List<ActorTestKit> nodes = List.of(ActorTestKit.create("gov", config), ActorTestKit.create("gov", config),
                ActorTestKit.create("gov", config));
        try {
            var seed = Cluster.get(nodes.get(0).system()).selfMember().address();
            for (ActorTestKit n : nodes) Cluster.get(n.system()).manager().tell(Join.create(seed));
            waitUntil(Duration.ofSeconds(20), () -> nodes.stream().allMatch(n ->
                    java.util.stream.StreamSupport.stream(Cluster.get(n.system()).state().getMembers().spliterator(), false)
                            .filter(m -> m.status() == MemberStatus.up()).count() == 3));
            List<Kin> runtimes = nodes.stream().map(n -> Kin.builder(n.system())
                    .extension(Governance.extension())
                    .modelGateway(new ScriptedModelGateway(r -> reply(r, "ok")))
                    .agent(def("clustered").tool("refund", ApprovalRule.always("ops")).build())
                    .start()).toList();
            Governance.Outcome o = await(Governance.of(runtimes.get(0)).changePolicy(ADMIN,
                    List.of(new PolicyChange.SetAutonomy("clustered", Autonomy.FULL)), -1, "trusted now"));
            assertThat(o.done()).as(o.message()).isTrue();
            waitUntil(Duration.ofSeconds(10), () -> runtimes.stream().allMatch(rt ->
                    Governance.of(rt).policyInForce().autonomyOf("clustered") == Autonomy.FULL));
            for (Kin rt : runtimes) {
                assertThat(rt.services().approvals.ruleFor("clustered", "refund", ApprovalRule.always("ops")).mode())
                        .isEqualTo(com.provenmap.kin.approval.ApprovalMode.NEVER_ASK);
            }
            // A node that starts later reads the current policy.
            assertThat(Policy.diff(Governance.of(runtimes.get(1)).policyInForce(), Governance.of(runtimes.get(2)).policyInForce()))
                    .isEmpty();
        } finally {
            for (int i = nodes.size() - 1; i >= 0; i--) nodes.get(i).shutdownTestKit();
        }
    }

    @Test
    void aDayOfAuditEntriesTooLargeForOneMessageIsReadFromEveryNode() {
        var config = ConfigFactory.parseString("""
                pekko.cluster.min-nr-of-members = 1
                pekko.actor.testkit.typed.system-shutdown-default = 30s
                pekko.actor.testkit.typed.throw-on-shutdown-timeout = off
                """).withFallback(TestSupport.config());
        List<ActorTestKit> nodes = List.of(ActorTestKit.create("big", config), ActorTestKit.create("big", config));
        try {
            var seed = Cluster.get(nodes.get(0).system()).selfMember().address();
            for (ActorTestKit n : nodes) Cluster.get(n.system()).manager().tell(Join.create(seed));
            waitUntil(Duration.ofSeconds(20), () -> nodes.stream().allMatch(n ->
                    java.util.stream.StreamSupport.stream(Cluster.get(n.system()).state().getMembers().spliterator(), false)
                            .filter(m -> m.status() == MemberStatus.up()).count() == 2));
            List<Kin> runtimes = nodes.stream().map(n -> Kin.builder(n.system()).extension(Governance.extension())
                    .modelGateway(new ScriptedModelGateway(r -> reply(r, "ok"))).start()).toList();
            // About 800 KB that does not compress, against a limit of 256 KiB for one message between nodes.
            var random = new java.util.Random(7);
            java.time.Instant at = java.time.Instant.now().minusSeconds(1);
            for (int i = 0; i < 80; i++) {
                byte[] noise = new byte[7_500];
                random.nextBytes(noise);
                await(Governance.of(runtimes.get(0)).auditLog().record(new AuditEntry("big-" + i, at, "ola", "X", "agent", "a",
                        "big", Json.object().put("noise", java.util.Base64.getEncoder().encodeToString(noise)), null, "DONE", null)));
            }
            // One of the two nodes does not hold the day.
            for (Kin rt : runtimes) {
                assertThat(await(Governance.of(rt).audit(ADMIN, AuditQuery.lastDays(1).text("big")))).extracting(AuditEntry::id)
                        .doesNotHaveDuplicates().hasSize(80);
            }
        } finally {
            for (int i = nodes.size() - 1; i >= 0; i--) nodes.get(i).shutdownTestKit();
        }
    }

    @Test
    void aNodeWithoutGovernanceIsReportedByEveryOtherNode() {
        var config = ConfigFactory.parseString("""
                pekko.cluster.min-nr-of-members = 1
                pekko.actor.testkit.typed.system-shutdown-default = 30s
                pekko.actor.testkit.typed.throw-on-shutdown-timeout = off
                """).withFallback(TestSupport.config());
        List<ActorTestKit> nodes = List.of(ActorTestKit.create("mixed", config), ActorTestKit.create("mixed", config));
        try {
            var seed = Cluster.get(nodes.get(0).system()).selfMember().address();
            for (ActorTestKit n : nodes) Cluster.get(n.system()).manager().tell(Join.create(seed));
            waitUntil(Duration.ofSeconds(20), () -> nodes.stream().allMatch(n ->
                    java.util.stream.StreamSupport.stream(Cluster.get(n.system()).state().getMembers().spliterator(), false)
                            .filter(m -> m.status() == MemberStatus.up()).count() == 2));
            Kin with = Kin.builder(nodes.get(0).system()).extension(Governance.extension())
                    .modelGateway(new ScriptedModelGateway(r -> reply(r, "ok"))).start();
            Kin without = Kin.builder(nodes.get(1).system())
                    .modelGateway(new ScriptedModelGateway(r -> reply(r, "ok"))).start();
            waitUntil(Duration.ofSeconds(15), () -> !with.extensionDifferences().isEmpty() && !without.extensionDifferences().isEmpty());
            assertThat(with.extensionDifferences().values()).containsExactly(List.of());
            assertThat(without.extensionDifferences().values())
                    .containsExactly(List.of(com.provenmap.kin.governance.GovernanceExtension.class.getName()));
        } finally {
            for (int i = nodes.size() - 1; i >= 0; i--) nodes.get(i).shutdownTestKit();
        }
    }
}
