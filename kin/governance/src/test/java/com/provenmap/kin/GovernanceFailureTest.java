package com.provenmap.kin;

import com.typesafe.config.ConfigFactory;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.governance.PolicyChange;
import com.provenmap.kin.governance.PolicyVersion;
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

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

/** Governance when the policy is not loaded yet, or an update is lost. */
class GovernanceFailureTest {

    record Refund() implements Tool {
        public ToolDescriptor descriptor() {
            return new ToolDescriptor("refund", "Refunds", Json.parse("{\"type\":\"object\"}"), null, false, true, null);
        }

        public CompletionStage<com.fasterxml.jackson.databind.JsonNode> invoke(ToolInvocation inv) {
            return CompletableFuture.completedFuture(Json.object());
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
