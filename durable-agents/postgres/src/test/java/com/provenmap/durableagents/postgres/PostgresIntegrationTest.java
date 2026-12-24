package com.provenmap.durableagents.postgres;

import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.payload.PayloadStore;
import com.provenmap.durableagents.replay.ReplayOptions;
import com.provenmap.durableagents.replay.ReplayReport;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.workflow.StartOptions;
import com.provenmap.durableagents.workflow.WorkflowResult;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.provenmap.durableagents.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

/** Durable Agents on a real Postgres: journal, payload store, queries, and recovery after a full restart. */
class PostgresIntegrationTest {

    static DevPostgres pg;

    @BeforeAll
    static void startDatabase() {
        pg = DevPostgres.startTemporary();
        ActorTestKit kit = ActorTestKit.create("schema", config());
        try {
            await(DurableAgentsSchema.create(PostgresPayloadStore.forSystem(kit.system()).connectionFactory()));
            // Running it again changes nothing.
            await(DurableAgentsSchema.create(PostgresPayloadStore.forSystem(kit.system()).connectionFactory()));
        } finally {
            kit.shutdownTestKit();
        }
    }

    @AfterAll
    static void stopDatabase() {
        if (pg != null) pg.close();
    }

    static Config config() {
        return pg.config().withFallback(ConfigFactory.parseString("""
                pekko.actor.provider = cluster
                pekko.remote.artery.canonical.hostname = 127.0.0.1
                pekko.remote.artery.canonical.port = 0
                pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                pekko.cluster.sharding.entity-restart-backoff = 100ms
                pekko.cluster.sharding.distributed-data.durable.keys = []
                pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
                pekko.loggers = ["org.apache.pekko.event.slf4j.Slf4jLogger"]
                pekko.logging-filter = "org.apache.pekko.event.slf4j.Slf4jLoggingFilter"
                pekko.coordinated-shutdown.exit-jvm = off
                durable-agents.ask-timeout = 10s
                """)).withFallback(ConfigFactory.load());
    }

    static ActorTestKit node() {
        ActorTestKit kit = ActorTestKit.create("pg", config());
        Cluster cluster = Cluster.get(kit.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        waitUntil(Duration.ofSeconds(20), () -> cluster.selfMember().status() == MemberStatus.up());
        return kit;
    }

    static DurableAgents runtime(ActorTestKit kit) {
        PayloadStore payloads = PostgresPayloadStore.forSystem(kit.system());
        return DurableAgents.builder(kit.system())
                .payloadStore(payloads)
                .modelGateway(new ScriptedModelGateway(r -> reply(r, "Echo: " + ScriptedModelGateway.lastUserText(r))))
                .tools(new ToolRegistry())
                .agent(AgentDefinition.builder("echo", "1").prompt("echo", "1", "Repeat the message.").model("m").build())
                .start();
    }

    @Test
    void survivesAFullRestart() {
        ActorTestKit first = node();
        String workflowInstance = "pg-wf-1";
        try {
            DurableAgents runtime = runtime(first);
            TurnResult r = await(runtime.agents().ask("echo", "pg-s1", "hello from Postgres"));
            assertThat(r.text()).isEqualTo("Echo: hello from Postgres");

            await(runtime.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"pg-flow","start":"greet","nodes":[
                      {"id":"greet","type":"agent","agent":"echo","input":"input.text","next":"check"},
                      {"id":"check","type":"human","role":"pg-reviewer","input":"state.greet","next":"end"},
                      {"id":"end","type":"end","result":"{'said': state.greet.text, 'by': state.check.by}"}]}"""), "test"));
            await(runtime.workflows().start("pg-flow", workflowInstance, Json.parse("{\"text\":\"restart me\"}"),
                    StartOptions.defaults().subject("customer-7")));
            waitUntil(Duration.ofSeconds(10), () -> !await(runtime.tasks().pending("pg-reviewer")).isEmpty());
        } finally {
            first.shutdownTestKit();
        }

        // A new actor system on the same database: the task and the waiting workflow are still there.
        ActorTestKit second = node();
        try {
            DurableAgents runtime = runtime(second);
            List<PendingTask> tasks = await(runtime.tasks().pending("pg-reviewer"));
            assertThat(tasks).hasSize(1);
            assertThat(tasks.get(0).details().path("text").asText()).isEqualTo("Echo: restart me");
            await(runtime.tasks().decide(tasks.get(0).task().taskId(), Decision.complete(Json.object(), "reviewer-1")));
            WorkflowResult result = await(runtime.workflows().awaitResult(workflowInstance, Duration.ofSeconds(15)));
            assertThat(result.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
            assertThat(result.result().path("said").asText()).isEqualTo("Echo: restart me");
            assertThat(result.result().path("by").asText()).isEqualTo("reviewer-1");

            TurnResult again = await(runtime.agents().ask("echo", "pg-s1", "second turn"));
            assertThat(again.text()).isEqualTo("Echo: second turn");

            // Replay reads the journal through the r2dbc query plugin.
            ReplayReport report = await(runtime.replay().stepReplay("echo", "pg-s1", ReplayOptions.sameModel()));
            assertThat(report.compared()).isEqualTo(2);
            assertThat(report.allMatch()).isTrue();
        } finally {
            second.shutdownTestKit();
        }
    }

    @Test
    void payloadStoreWritesReadsAndErases() {
        ActorTestKit kit = ActorTestKit.create("payloads", config());
        try {
            PostgresPayloadStore store = PostgresPayloadStore.forSystem(kit.system());
            JsonNode body = Json.object().put("text", "Ship to 1 Main Street");
            await(store.putAll(List.of(new PayloadStore.Payload("p1", "subject-9", body),
                    new PayloadStore.Payload("p2", "subject-9", Json.object().put("n", 2)),
                    new PayloadStore.Payload("p3", null, Json.object().put("n", 3)))));
            // Writing the same id again is ignored.
            await(store.putAll(List.of(new PayloadStore.Payload("p1", "subject-9", Json.object()))));
            assertThat(await(store.get("p1"))).contains(body);
            Map<String, JsonNode> all = await(store.getAll(List.of("p1", "p2", "p3", "missing")));
            assertThat(all).containsOnlyKeys("p1", "p2", "p3");
            assertThat(await(store.eraseSubject("subject-9"))).isEqualTo(2);
            assertThat(await(store.get("p1"))).isEqualTo(Optional.empty());
            assertThat(await(store.get("p3"))).isPresent();
        } finally {
            kit.shutdownTestKit();
        }
    }

    static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future did not complete: " + e, e);
        }
    }

    static void waitUntil(Duration max, BooleanSupplier condition) {
        long deadline = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Condition not met within " + max);
    }
}
