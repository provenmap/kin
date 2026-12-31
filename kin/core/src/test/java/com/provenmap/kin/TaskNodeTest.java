package com.provenmap.kin;

import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.participant.AssignmentPolicy;
import com.provenmap.kin.participant.Capability;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.participant.Person;
import com.provenmap.kin.participant.Presence;
import com.provenmap.kin.participant.Registration;
import com.provenmap.kin.participant.StaticPersonDirectory;
import com.provenmap.kin.workflow.PublishResult;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.ValidationResult;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/** Participants phase 1: the task node, assignment by capability, people and agents as assignees. */
class TaskNodeTest {

    static ActorTestKit kit;
    static Kin runtime;
    static JournalRecorder journal;
    static final AtomicReference<AssignmentPolicy> policy = new AtomicReference<>(AssignmentPolicy.AS_DECLARED);

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = JournalRecorder.install(kit.system());
        runtime = Kin.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r,
                        "{\"decision\":\"APPROVE\",\"note\":\"small amount, approved by policy\"}")))
                .people(StaticPersonDirectory.of(
                        new Person("tn-ana", "Ana Lopez", List.of(Capability.of("tn-pii")), null)))
                .agent(AgentDefinition.builder("tn-auto", "1").systemPrompt("auto", "1", "Approve small refunds.")
                        .model("test").capability("tn-agent").outputSchema(Json.parse("""
                                {"type":"object","required":["decision"],"properties":{"decision":{"type":"string"},"note":{"type":"string"}}}"""))
                        .build())
                .assignmentPolicy((w, n, in) -> policy.get().allowedKinds(w, n, in))
                .start();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static void register(String capability, String... people) {
        for (String p : people) await(runtime.directory().register(Registration.of(ParticipantId.person(p), Capability.of(capability))));
    }

    static void publish(String id, String taskNode) {
        String json = "{\"schemaVersion\":\"1\",\"id\":\"" + id + "\",\"start\":\"review\",\"nodes\":[" + taskNode
                + ",{\"id\":\"done\",\"type\":\"end\",\"result\":\"state.review\"}]}";
        PublishResult r = await(runtime.workflows().publish(Json.parse(json), "test"));
        assertThat(r.published()).as(r.validation().toString()).isTrue();
    }

    static void start(String workflow, String instance, String input) {
        await(runtime.workflows().start(workflow, instance, Json.parse(input), StartOptions.defaults()));
    }

    /** The open task of {@code instance} in the participant's inbox, once it arrives. */
    static PendingTask waitFor(ParticipantId p, String instance) {
        waitUntil(Duration.ofSeconds(5), () -> find(p, instance).isPresent());
        return find(p, instance).orElseThrow();
    }

    static Optional<PendingTask> find(ParticipantId p, String instance) {
        return await(runtime.tasks().pendingFor(p)).stream().filter(t -> t.task().source().endsWith("/" + instance)).findFirst();
    }

    static long assignedEvents(String instance) {
        return journal.forPrefix("kin-workflow|" + instance).stream()
                .filter(w -> w.event().getClass().getSimpleName().equals("TaskAssigned")).count();
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void theSameDirectoryStateGivesTheSameChoice() {
        register("tn-same", "tn-s2", "tn-s1");
        publish("tn-same-flow", "{\"id\":\"review\",\"type\":\"task\",\"assignTo\":{\"capability\":\"tn-same\"},\"next\":\"done\"}");
        for (String inst : List.of("tn-same-1", "tn-same-2")) {
            start("tn-same-flow", inst, "{}");
            PendingTask t = waitFor(ParticipantId.person("tn-s1"), inst);
            await(runtime.tasks().decide(t.task().taskId(), Decision.approve("tn-s1")));
            WorkflowResult r = await(runtime.workflows().awaitResult(inst, Duration.ofSeconds(5)));
            assertThat(r.result().path("by").asText()).isEqualTo("tn-s1");
            waitUntil(Duration.ofSeconds(5), () -> runtime.directory().workload(ParticipantId.person("tn-s1")) == 0);
        }
    }

    @Test
    void aCrashAfterAssignmentOffersTheTaskToTheSamePersonOnce() {
        register("tn-crash", "tn-c1", "tn-c2");
        publish("tn-crash-flow", "{\"id\":\"review\",\"type\":\"task\",\"assignTo\":{\"capability\":\"tn-crash\"},\"next\":\"done\"}");
        start("tn-crash-flow", "tn-crash-1", "{}");
        PendingTask before = waitFor(ParticipantId.person("tn-c1"), "tn-crash-1");
        runtime.workflows().simulateCrash("tn-crash-1");
        // Give recovery time to offer again, then check nothing moved or doubled.
        sleep(1500);
        assertThat(await(runtime.workflows().status("tn-crash-1")).status()).isEqualTo(WorkflowStatus.Status.RUNNING);
        assertThat(assignedEvents("tn-crash-1")).isEqualTo(1);
        assertThat(await(runtime.tasks().pendingFor(ParticipantId.person("tn-c1"))).stream()
                .filter(t -> t.task().source().endsWith("/tn-crash-1")).count()).isEqualTo(1);
        assertThat(find(ParticipantId.person("tn-c2"), "tn-crash-1")).isEmpty();
        assertThat(await(runtime.tasks().decide(before.task().taskId(), Decision.approve("tn-c1"))).accepted()).isTrue();
        assertThat(await(runtime.workflows().awaitResult("tn-crash-1", Duration.ofSeconds(5))).status())
                .isEqualTo(WorkflowStatus.Status.COMPLETED);
    }

    @Test
    void declinesMoveTheTaskOnAndNeverBackAwayPeopleAreSkippedAndDelegatesCanDecide() {
        register("tn-dec", "tn-d1", "tn-d2", "tn-d3");
        ParticipantId d1 = ParticipantId.person("tn-d1"), d2 = ParticipantId.person("tn-d2"), d3 = ParticipantId.person("tn-d3");
        runtime.directory().setPresence(d1, Presence.State.AWAY);
        publish("tn-dec-flow", "{\"id\":\"review\",\"type\":\"task\",\"role\":\"tn-dec-desk\","
                + "\"assignTo\":{\"capability\":\"tn-dec\"},\"next\":\"done\"}");
        start("tn-dec-flow", "tn-dec-1", "{}");
        PendingTask t = waitFor(d2, "tn-dec-1");                     // d1 is away
        assertThat(await(runtime.tasks().decline(t.task().taskId(), "tn-d1", "not mine")).accepted()).isFalse();
        assertThat(await(runtime.tasks().decline(t.task().taskId(), "tn-d2", "on leave tomorrow")).accepted()).isTrue();
        waitFor(d3, "tn-dec-1");
        assertThat(find(d2, "tn-dec-1")).isEmpty();
        assertThat(await(runtime.tasks().decline(t.task().taskId(), "person:tn-d3", "conflict")).accepted()).isTrue();
        // Nobody left: the task waits in the node's role inbox, and is never offered back to d2 or d3.
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("tn-dec-desk")).stream()
                .anyMatch(p -> p.task().source().endsWith("/tn-dec-1")));
        assertThat(find(d2, "tn-dec-1")).isEmpty();
        assertThat(find(d3, "tn-dec-1")).isEmpty();
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("desk-lead")));
        assertThat(await(runtime.workflows().awaitResult("tn-dec-1", Duration.ofSeconds(5))).status())
                .isEqualTo(WorkflowStatus.Status.COMPLETED);

        // Delegation: d1 is back, takes the next task, and passes it to d3.
        runtime.directory().setPresence(d1, Presence.State.AVAILABLE);
        start("tn-dec-flow", "tn-dec-2", "{}");
        PendingTask t2 = waitFor(d1, "tn-dec-2");
        assertThat(await(runtime.tasks().delegate(t2.task().taskId(), "tn-d1", d3)).accepted()).isTrue();
        waitFor(d3, "tn-dec-2");
        Tasks.DecisionResult byOther = await(runtime.tasks().decide(t2.task().taskId(), Decision.approve("tn-d2")));
        assertThat(byOther.accepted()).isFalse();
        assertThat(byOther.message()).contains("assigned to");
        assertThat(await(runtime.tasks().decide(t2.task().taskId(), Decision.approve("tn-d3"))).accepted()).isTrue();
        assertThat(await(runtime.workflows().awaitResult("tn-dec-2", Duration.ofSeconds(5))).result().path("by").asText())
                .isEqualTo("tn-d3");
    }

    @Test
    void goingAwayHandsOfferedTasksToTheNextCandidate() {
        register("tn-away", "tn-a1", "tn-a2");
        publish("tn-away-flow", "{\"id\":\"review\",\"type\":\"task\",\"assignTo\":{\"capability\":\"tn-away\"},\"next\":\"done\"}");
        start("tn-away-flow", "tn-away-1", "{}");
        waitFor(ParticipantId.person("tn-a1"), "tn-away-1");
        runtime.directory().setPresence(ParticipantId.person("tn-a1"), Presence.State.AWAY);
        waitFor(ParticipantId.person("tn-a2"), "tn-away-1");
        assertThat(find(ParticipantId.person("tn-a1"), "tn-away-1")).isEmpty();
    }

    @Test
    void withWaitForFreeATaskWaitsForAPersonInsteadOfGoingToTheRoleInbox() {
        register("tn-wait", "tn-w1");
        ParticipantId w1 = ParticipantId.person("tn-w1");
        runtime.directory().setPresence(w1, Presence.State.AWAY);
        publish("tn-wait-flow", "{\"id\":\"review\",\"type\":\"task\",\"role\":\"tn-wait-desk\","
                + "\"assignTo\":{\"capability\":\"tn-wait\",\"waitForFree\":true},\"next\":\"done\"}");
        start("tn-wait-flow", "tn-wait-1", "{}");
        sleep(600);
        assertThat(await(runtime.tasks().pending("tn-wait-desk"))).isEmpty();
        assertThat(find(w1, "tn-wait-1")).isEmpty();
        assertThat(await(runtime.workflows().status("tn-wait-1")).status()).isEqualTo(WorkflowStatus.Status.RUNNING);

        runtime.directory().setPresence(w1, Presence.State.AVAILABLE);
        PendingTask t = waitFor(w1, "tn-wait-1");
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("tn-w1")));
        assertThat(await(runtime.workflows().awaitResult("tn-wait-1", Duration.ofSeconds(5))).result().path("by").asText())
                .isEqualTo("tn-w1");
    }

    @Test
    void aTimeoutEscalatesToTheEscalationCapability() {
        register("tn-esc", "tn-e1");
        register("tn-esc-lead", "tn-lead");
        publish("tn-esc-flow", "{\"id\":\"review\",\"type\":\"task\",\"timeout\":\"PT0.4S\",\"escalateTo\":\"tn-esc-lead\","
                + "\"assignTo\":{\"capability\":\"tn-esc\"},\"next\":\"done\"}");
        start("tn-esc-flow", "tn-esc-1", "{}");
        waitFor(ParticipantId.person("tn-e1"), "tn-esc-1");
        PendingTask t = waitFor(ParticipantId.person("tn-lead"), "tn-esc-1");
        assertThat(find(ParticipantId.person("tn-e1"), "tn-esc-1")).isEmpty();
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("tn-lead")));
        assertThat(await(runtime.workflows().awaitResult("tn-esc-1", Duration.ofSeconds(5))).result().path("by").asText())
                .isEqualTo("tn-lead");
    }

    @Test
    void thePolicyAloneMovesTheStepBetweenAnAgentAndAPerson() {
        register("tn-agent", "tn-human");
        publish("tn-agent-flow", "{\"id\":\"review\",\"type\":\"task\","
                + "\"assignTo\":{\"capability\":\"tn-agent\",\"kinds\":[\"person\",\"agent\"]},\"next\":\"done\"}");
        // Agents may take amounts up to 50.
        policy.set((w, n, in) -> in.path("amount").asInt() <= 50
                ? Set.of(ParticipantId.Kind.PERSON, ParticipantId.Kind.AGENT) : Set.of(ParticipantId.Kind.PERSON));
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.directory().find("tn-agent", Set.of(ParticipantId.Kind.AGENT))).isEmpty());
        start("tn-agent-flow", "tn-agent-small", "{\"amount\":20}");
        WorkflowResult small = await(runtime.workflows().awaitResult("tn-agent-small", Duration.ofSeconds(10)));
        assertThat(small.result().path("by").asText()).isEqualTo("agent:tn-auto");
        assertThat(small.result().path("decision").asText()).isEqualTo("APPROVE");

        start("tn-agent-flow", "tn-agent-big", "{\"amount\":200}");
        waitFor(ParticipantId.person("tn-human"), "tn-agent-big");

        policy.set(AssignmentPolicy.PEOPLE_ONLY);
        start("tn-agent-flow", "tn-agent-small-2", "{\"amount\":20}");
        waitFor(ParticipantId.person("tn-human"), "tn-agent-small-2");
        policy.set(AssignmentPolicy.AS_DECLARED);
    }

    @Test
    void aLimitInTheWhenExpressionChoosesWhoMayTakeIt() {
        await(runtime.directory().register(Registration.of(ParticipantId.person("tn-l-small"),
                Capability.of("tn-limit", Json.parse("{\"maxAmount\":100}")))));
        await(runtime.directory().register(Registration.of(ParticipantId.person("tn-l-big"),
                Capability.of("tn-limit", Json.parse("{\"maxAmount\":1000}")))));
        publish("tn-limit-flow", "{\"id\":\"review\",\"type\":\"task\",\"assignTo\":{\"capability\":\"tn-limit\","
                + "\"when\":\"input.amount <= limits.maxAmount\"},\"next\":\"done\"}");
        start("tn-limit-flow", "tn-limit-1", "{\"amount\":500}");
        waitFor(ParticipantId.person("tn-l-big"), "tn-limit-1");
    }

    @Test
    void noPersonsNameReachesTheJournal() {
        publish("tn-pii-flow", "{\"id\":\"review\",\"type\":\"task\",\"assignTo\":{\"capability\":\"tn-pii\"},\"next\":\"done\"}");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.directory().find("tn-pii", null)).isEmpty());
        start("tn-pii-flow", "tn-pii-1", "{}");
        PendingTask t = waitFor(ParticipantId.person("tn-ana"), "tn-pii-1");
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("tn-ana")));
        await(runtime.workflows().awaitResult("tn-pii-1", Duration.ofSeconds(5)));
        assertThat(journal.all()).isNotEmpty();
        assertThat(journal.all()).noneMatch(w -> w.json().contains("Ana Lopez"));
    }

    @Test
    void theValidatorChecksTaskNodes() {
        String ok = "{\"schemaVersion\":\"1\",\"id\":\"v\",\"start\":\"a\",\"nodes\":[{\"id\":\"a\",\"type\":\"task\","
                + "\"assignTo\":{\"capability\":\"x\",\"kinds\":[\"person\",\"agent\"]},\"next\":\"e\"},{\"id\":\"e\",\"type\":\"end\"}]}";
        assertThat(runtime.workflows().validate(Json.parse(ok)).valid()).isTrue();
        String noCap = ok.replace("\"assignTo\":{\"capability\":\"x\",\"kinds\":[\"person\",\"agent\"]},", "");
        ValidationResult r1 = runtime.workflows().validate(Json.parse(noCap));
        assertThat(r1.valid()).isFalse();
        assertThat(r1.errors().toString()).contains("assignTo.capability");
        String badKind = ok.replace("\"agent\"", "\"martian\"");
        assertThat(runtime.workflows().validate(Json.parse(badKind)).valid()).isFalse();
        String badWhen = ok.replace("\"kinds\"", "\"when\":\"input.amount <=\",\"kinds\"");
        assertThat(runtime.workflows().validate(Json.parse(badWhen)).valid()).isFalse();
    }
}
