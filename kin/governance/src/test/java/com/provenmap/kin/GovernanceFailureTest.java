package com.provenmap.kin;

import com.typesafe.config.ConfigFactory;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.governance.AuditEntry;
import com.provenmap.kin.governance.AuditLog;
import com.provenmap.kin.governance.AuditQuery;
import com.provenmap.kin.governance.ConsoleRole;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.governance.PolicyChange;
import com.provenmap.kin.governance.PolicyVersion;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.RoleGrant;
import com.provenmap.kin.governance.ToolSwitch;
import com.provenmap.kin.governance.internal.PolicyCache;
import com.provenmap.kin.governance.internal.PolicyEntity;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ModelRequest;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.model.ToolSpec;
import com.provenmap.kin.tool.Tool;
import com.provenmap.kin.tool.ToolDescriptor;
import com.provenmap.kin.tool.ToolInvocation;
import com.provenmap.kin.tool.ToolRegistry;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;
import org.apache.pekko.cluster.sharding.typed.javadsl.Entity;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.apache.pekko.persistence.testkit.javadsl.PersistenceTestKit;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Governance when the audit log cannot be written, the policy is not loaded yet, or an update is lost. */
class GovernanceFailureTest {

    static final Principal ADMIN = Principal.of("ada", RoleGrant.of(ConsoleRole.ADMIN));
    static final Principal VIEWER = Principal.of("vic", RoleGrant.of(ConsoleRole.VIEWER));

    record Refund() implements Tool {
        public ToolDescriptor descriptor() {
            return new ToolDescriptor("refund", "Refunds", Json.parse("{\"type\":\"object\"}"), null, false, true, null);
        }

        public CompletionStage<com.fasterxml.jackson.databind.JsonNode> invoke(ToolInvocation inv) {
            return CompletableFuture.completedFuture(Json.object());
        }
    }

    /** Keeps entries in memory, and fails the writes it is told to. */
    static final class FlakyLog implements AuditLog {
        final List<AuditEntry> written = new CopyOnWriteArrayList<>();
        final List<AuditEntry> failed = new CopyOnWriteArrayList<>();
        volatile Predicate<AuditEntry> fails = e -> false;
        volatile boolean hangs;

        public CompletionStage<Void> record(AuditEntry e) {
            if (hangs) return new CompletableFuture<>();
            if (fails.test(e)) {
                failed.add(e);
                return CompletableFuture.failedFuture(new java.io.IOException("the log is down"));
            }
            written.add(e);
            return CompletableFuture.completedFuture(null);
        }

        public CompletionStage<List<AuditEntry>> search(AuditQuery q) {
            return CompletableFuture.completedFuture(List.copyOf(written));
        }
    }

    static Kin.Builder builder(ActorTestKit kit, List<ModelRequest> seen) {
        return Kin.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> {
                    seen.add(r);
                    return reply(r, "ok");
                }))
                .tools(new ToolRegistry().register(new Refund()))
                .agent(AgentDefinition.builder("clerk", "1").systemPrompt("c", "1", "Clerk.").model("m").tool("refund").build());
    }

    @Test
    void anActionIsNotTakenUnlessTheLogHasItFirstAndItsOutcomeIsWrittenAgainUntilItIs() {
        ActorTestKit kit = TestSupport.testKit();
        try {
            FlakyLog log = new FlakyLog();
            Kin runtime = builder(kit, new CopyOnWriteArrayList<>()).extension(Governance.extension(log)).start();
            Governance gov = Governance.of(runtime);

            await(runtime.agents().pause("clerk", "ada", "before the test"));
            log.fails = e -> true;
            assertThatThrownBy(() -> gov.resumeAgent(ADMIN, "clerk", "fixed").toCompletableFuture().join())
                    .hasRootCauseInstanceOf(IllegalStateException.class).hasMessageContaining("Nothing was done");
            assertThat(await(runtime.agents().status("clerk")).paused()).isTrue();
            assertThat(log.failed).extracting(AuditEntry::outcome).containsOnly("STARTED").hasSize(2);
            await(runtime.agents().resume("clerk", "ada"));

            // The log takes the start, and then is down for the first two tries of the outcome.
            log.failed.clear();
            log.fails = e -> !e.outcome().equals("STARTED") && log.failed.size() < 2;
            assertThat(await(gov.pauseAgent(ADMIN, "clerk", "spike")).done()).isTrue();
            assertThat(await(runtime.agents().status("clerk")).paused()).isTrue();
            assertThat(log.written).extracting(AuditEntry::outcome).containsExactly("STARTED");
            waitUntil(Duration.ofSeconds(8), () -> log.written.size() == 2);
            assertThat(log.written).extracting(AuditEntry::outcome).containsExactly("STARTED", "DONE");
            assertThat(log.written.get(1).id()).isEqualTo(log.written.get(0).id());
            assertThat(log.written.get(0).before().path("paused").asBoolean()).isFalse();

            // A refusal is tried again too.
            log.failed.clear();
            log.fails = e -> log.failed.isEmpty();
            assertThatThrownBy(() -> gov.pauseAgent(VIEWER, "clerk", "x").toCompletableFuture().join());
            waitUntil(Duration.ofSeconds(5), () -> log.written.size() == 3);
            assertThat(log.written.get(2).outcome()).isEqualTo("REFUSED");
        } finally {
            kit.shutdownTestKit();
        }
    }

    @Test
    void pausingAndCancellingWorkWhileTheLogIsDownAndAreWrittenOnceItIsBack() {
        ActorTestKit kit = TestSupport.testKit();
        try {
            FlakyLog log = new FlakyLog();
            Kin runtime = builder(kit, new CopyOnWriteArrayList<>()).extension(Governance.extension(log)).start();
            Governance gov = Governance.of(runtime);
            assertThat(await(runtime.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"waits","start":"wait","nodes":[
                      {"id":"wait","type":"event","event":"never","correlation":"instance.id","next":"done"},
                      {"id":"done","type":"end"}]}"""), "test")).published()).isTrue();
            await(runtime.workflows().start("waits", "w-1", Json.object(), com.provenmap.kin.workflow.StartOptions.defaults()));

            log.fails = e -> true;
            List<Governance.Outcome> stops = List.of(
                    await(gov.pauseAgent(ADMIN, "clerk", "spike")), await(gov.pauseAllAgents(ADMIN, "spike")),
                    await(gov.pauseSession(ADMIN, "clerk", "s-1", "spike")), await(gov.cancelTurn(ADMIN, "clerk", "s-1", "t-1", "spike")),
                    await(gov.cancelWorkflow(ADMIN, "w-1", "spike")), await(gov.pauseTrigger(ADMIN, "nightly", "spike")),
                    await(gov.pauseRobot(ADMIN, "R-1", "spike")));
            assertThat(stops).allSatisfy(o -> {
                assertThat(o.done()).as(o.message()).isTrue();
                assertThat(o.message()).contains("The audit log could not be written yet");
            });
            assertThat(await(runtime.agents().status("clerk")).paused()).isTrue();
            assertThat(await(runtime.workflows().status("w-1")).status())
                    .isEqualTo(com.provenmap.kin.workflow.WorkflowStatus.Status.CANCELLED);
            assertThat(gov.policyInForce().triggerPaused("nightly")).isTrue();

            // The roles are checked as always, and starting things again waits for the log.
            assertThatThrownBy(() -> gov.pauseAgent(VIEWER, "clerk", "x").toCompletableFuture().join())
                    .hasRootCauseInstanceOf(com.provenmap.kin.governance.NotAllowedException.class);
            assertThatThrownBy(() -> gov.resumeAgent(ADMIN, "clerk", "x").toCompletableFuture().join())
                    .hasMessageContaining("Nothing was done");
            assertThat(log.written).isEmpty();

            log.fails = e -> false;
            waitUntil(Duration.ofSeconds(15), () -> log.written.size() == 8);
            assertThat(log.written).filteredOn(e -> e.by().equals("ada")).allMatch(e -> e.outcome().equals("DONE"))
                    .extracting(AuditEntry::action).containsExactlyInAnyOrder("PAUSE_AGENT", "PAUSE_ALL_AGENTS", "PAUSE_SESSION",
                            "CANCEL_TURN", "CANCEL_WORKFLOW", "PAUSE_TRIGGER", "PAUSE_ROBOT");

            // A log that never answers holds a pause up for two seconds, not for good.
            await(runtime.agents().resume("clerk", "ada"));
            log.hangs = true;
            assertThat(await(gov.pauseAgent(ADMIN, "clerk", "again")).done()).isTrue();
            assertThat(await(runtime.agents().status("clerk")).paused()).isTrue();
        } finally {
            kit.shutdownTestKit();
        }
    }

    @Test
    void aNodeThatCannotReadThePolicyYetStartsNoTurnWithoutIt() throws Exception {
        // Without this the journal's circuit breaker opens, and stays open for longer than the test waits.
        ActorTestKit kit = ActorTestKit.create(ConfigFactory.parseString(
                "pekko.persistence.testkit.journal.circuit-breaker.max-failures = 1000000").withFallback(TestSupport.config()));
        Cluster cluster = Cluster.get(kit.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        try {
            // A policy from before this start, which cannot be read at first.
            String policyId = PolicyEntity.TYPE_KEY.name() + "|" + PolicyEntity.ID;
            PolicyChange off = new PolicyChange.SetToolSwitch("clerk", "refund", ToolSwitch.OFF);
            Policy policy = off.apply(Policy.empty()).withVersion(1);
            PersistenceTestKit journal = PersistenceTestKit.create(kit.system());
            journal.persistForRecovery(policyId, List.of(new PolicyEntity.PolicyChanged(new PolicyVersion(1, List.of(off), null,
                    List.of("x"), "ada", "why", Instant.now(), policy))));
            journal.failNextNReads(policyId, 100_000);

            List<ModelRequest> seen = new CopyOnWriteArrayList<>();
            Kin runtime = builder(kit, seen).extension(Governance.extension()).start();
            var turn = runtime.agents().ask("clerk", "s-1", "refund me");
            Thread.sleep(1500);
            assertThat(seen).isEmpty();
            journal.resetPolicy();
            assertThat(await(turn).text()).isEqualTo("ok");
            assertThat(seen.get(0).tools()).extracting(ToolSpec::name).doesNotContain("refund");
        } finally {
            kit.shutdownTestKit();
        }
    }

    @Test
    void aNodeThatMissedAPolicyUpdateReadsItOnTheTimer() {
        ActorTestKit kit = TestSupport.testKit();
        try {
            // An entity whose updates reach nobody.
            var feed = new com.provenmap.kin.activity.ActivityFeed(kit.system());
            ClusterSharding sharding = ClusterSharding.get(kit.system());
            sharding.init(Entity.of(PolicyEntity.TYPE_KEY, ec -> PolicyEntity.create(p -> {}, feed)));
            CompletableFuture<Void> loaded = new CompletableFuture<>();
            PolicyCache cache = new PolicyCache(kit.system(), loaded);
            cache.load(kit.system(), Duration.ofSeconds(3));
            await(loaded);
            assertThat(cache.current().version()).isZero();

            cache.refresh(kit.system(), Duration.ofSeconds(3), Duration.ofMillis(200));
            await(sharding.entityRefFor(PolicyEntity.TYPE_KEY, PolicyEntity.ID).<PolicyEntity.Result>ask(r ->
                    new PolicyEntity.Change(List.of(new PolicyChange.PauseTrigger("nightly", true)), -1, "ada", "why", r),
                    Duration.ofSeconds(3)));
            waitUntil(Duration.ofSeconds(5), () -> cache.current().triggerPaused("nightly"));
        } finally {
            kit.shutdownTestKit();
        }
    }
}
