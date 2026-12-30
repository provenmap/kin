package com.provenmap.durableagents.postgres;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.storage.AnotherInstanceRunningException;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolRegistry;
import org.apache.pekko.cluster.typed.Cluster;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Several instances of the simple start on one Postgres, which is all they need to find each other. */
class ClusterStartTest {

    static DevPostgres pg;

    @BeforeAll
    static void startDatabase() {
        pg = DevPostgres.startTemporary();
    }

    @AfterAll
    static void stopDatabase() {
        if (pg != null) pg.close();
    }

    static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static DurableAgents.Builder node(Postgres storage, int port) {
        return SimpleStartTest.builder(storage, new SimpleStartTest.Refunds())
                .setting("pekko.cluster.split-brain-resolver.stable-after", "3s")
                .cluster("127.0.0.1", port);
    }

    static long nodeRows() {
        return await(R2dbc.withConnection(pg.storage().directConnections(), c -> reactor.core.publisher.Flux.from(
                        c.createStatement("SELECT count(*) FROM cluster_one.durable_agents_node").execute())
                .flatMap(r -> r.map((row, meta) -> row.get(0, Long.class))).single()));
    }

    static int members(DurableAgents runtime) {
        int n = 0;
        for (var m : Cluster.get(runtime.system()).state().getMembers()) {
            if (m.status() == org.apache.pekko.cluster.MemberStatus.up()) n++;
        }
        return n;
    }

    @Test
    void threeInstancesStartedTogetherFormOneCluster() throws Exception {
        Postgres storage = pg.storage().schema("cluster_one");
        List<CompletableFuture<DurableAgents>> starting = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int port = freePort();
            starting.add(CompletableFuture.supplyAsync(() -> node(storage, port).start()));
        }
        List<DurableAgents> nodes = new ArrayList<>();
        try {
            for (CompletableFuture<DurableAgents> f : starting) nodes.add(f.get(90, TimeUnit.SECONDS));
            // One cluster of three, not three clusters of one.
            SimpleStartTest.waitUntil(Duration.ofSeconds(30), () -> nodes.stream().allMatch(n -> members(n) == 3));
            assertThat(nodeRows()).isEqualTo(3);

            // A session is the same session from every node.
            assertThat(await(nodes.get(0).agents().ask("support", "c1", "one")).text()).isEqualTo("messages so far: 1");
            assertThat(await(nodes.get(1).agents().ask("support", "c1", "two")).text()).isEqualTo("messages so far: 2");
            assertThat(await(nodes.get(2).agents().ask("support", "c1", "three")).text()).isEqualTo("messages so far: 3");

            // One node stops in an orderly way, as in a rolling deploy. The others carry on with its sessions.
            nodes.get(0).close();
            SimpleStartTest.waitUntil(Duration.ofSeconds(30), () -> members(nodes.get(1)) == 2 && members(nodes.get(2)) == 2);
            assertThat(nodeRows()).isEqualTo(2);
            assertThat(await(nodes.get(1).agents().ask("support", "c1", "four")).text()).isEqualTo("messages so far: 4");

            // Its replacement joins the two that are left.
            DurableAgents replacement = node(storage, freePort()).start();
            nodes.add(replacement);
            SimpleStartTest.waitUntil(Duration.ofSeconds(30), () -> members(replacement) == 3);
            assertThat(await(replacement.agents().ask("support", "c1", "five")).text()).isEqualTo("messages so far: 5");
        } finally {
            for (CompletableFuture<DurableAgents> f : starting) f.thenAccept(DurableAgents::close).exceptionally(e -> null);
            nodes.forEach(DurableAgents::close);
        }
    }

    @Test
    void aSingleInstanceAndAClusterDoNotMix() {
        Postgres storage = pg.storage().schema("cluster_two");
        // A cluster is running: an instance without clustering does not start.
        try (DurableAgents clustered = node(storage, freePort()).start()) {
            assertThatThrownBy(() -> SimpleStartTest.builder(storage, new SimpleStartTest.Refunds())
                    .waitForOtherInstance(Duration.ofSeconds(1)).start())
                    .isInstanceOf(AnotherInstanceRunningException.class)
                    .hasMessageContaining("a cluster node").hasMessageContaining("clustering off");
            assertThat(await(clustered.agents().ask("support", "m1", "hello")).text()).isEqualTo("messages so far: 1");
        }
        // An instance without clustering is running: one with clustering does not start.
        try (DurableAgents single = SimpleStartTest.builder(storage, new SimpleStartTest.Refunds()).start()) {
            assertThatThrownBy(() -> node(storage, freePort()).waitForOtherInstance(Duration.ofSeconds(1)).start())
                    .isInstanceOf(AnotherInstanceRunningException.class)
                    .hasMessageContaining("An instance without clustering is still running");
            assertThat(await(single.agents().ask("support", "m1", "again")).text()).isEqualTo("messages so far: 2");
        }
    }

    /** A refund that takes a moment and counts how often it was made. */
    public static final class SlowRefunds {
        static final AtomicInteger made = new AtomicInteger();
        final java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);

        @AgentTool(description = "Refunds an order")
        public Map<String, Object> refund(String orderId) throws InterruptedException {
            started.countDown();
            Thread.sleep(2000);
            made.incrementAndGet();
            return Map.of("orderId", orderId, "status", "refunded");
        }
    }

    @Test
    void aToolCallThatIsRunningAtShutdownFinishesFirst() throws Exception {
        Postgres storage = pg.storage().schema("cluster_three");
        SlowRefunds.made.set(0);
        SlowRefunds tools = new SlowRefunds();
        DurableAgents first = SimpleStartTest.builder(storage, tools).start();
        try {
            first.agents().ask("support", "w1", "refund my order");
            assertThat(tools.started.await(20, TimeUnit.SECONDS)).isTrue();
        } finally {
            first.close(); // while the refund is running
        }
        assertThat(SlowRefunds.made.get()).isEqualTo(1);

        // After the restart nobody is asked what happened to the refund, and it is not made again.
        try (DurableAgents second = SimpleStartTest.builder(storage, new SlowRefunds()).start()) {
            Thread.sleep(3000);
            assertThat(await(second.tasks().pending("operator"))).isEmpty();
            TurnResult next = await(second.agents().ask("support", "w1", "and now?"));
            assertThat(next.text()).isEqualTo("messages so far: 2");
            assertThat(SlowRefunds.made.get()).isEqualTo(1);
        }
    }

    static <T> T await(CompletionStage<T> stage) {
        return PostgresIntegrationTest.await(stage);
    }
}
