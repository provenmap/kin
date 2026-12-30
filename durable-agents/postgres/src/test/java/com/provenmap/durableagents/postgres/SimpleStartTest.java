package com.provenmap.durableagents.postgres;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.model.Role;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.storage.AnotherInstanceRunningException;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolRegistry;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.provenmap.durableagents.model.ScriptedModelGateway.callTool;
import static com.provenmap.durableagents.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.durableagents.model.ScriptedModelGateway.reply;
import static com.provenmap.durableagents.model.ScriptedModelGateway.toolResult;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The simple start on a real Postgres: no actor system in sight, one instance at a time. */
class SimpleStartTest {

    static DevPostgres pg;

    @BeforeAll
    static void startDatabase() {
        pg = DevPostgres.startTemporary();
    }

    @AfterAll
    static void stopDatabase() {
        if (pg != null) pg.close();
    }

    /** A refund tool that waits until the test lets it finish. */
    public static final class Refunds {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);

        @AgentTool(description = "Refunds an order")
        public Map<String, Object> refund(String orderId) throws InterruptedException {
            started.countDown();
            if (!finish.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("The test never released the refund");
            return Map.of("orderId", orderId, "status", "refunded");
        }
    }

    /** Answers with the number of user messages in the session, or refunds when asked to. */
    static ScriptedModelGateway model() {
        return new ScriptedModelGateway(r -> {
            String last = ScriptedModelGateway.lastUserText(r);
            if (last.startsWith("refund")) {
                return hasToolResult(r, "refund") ? reply(r, "Done: " + toolResult(r, "refund"))
                        : callTool(r, "", "refund", Map.of("orderId", "R-1"));
            }
            return reply(r, "messages so far: " + r.messages().stream().filter(m -> m.role() == Role.USER).count());
        });
    }

    static DurableAgents.Builder builder(Postgres storage, Object tools) {
        return DurableAgents.on(storage)
                .setting("pekko.loglevel", "WARNING")
                .modelGateway(model())
                .tools(new ToolRegistry().registerAnnotated(tools))
                .agent(AgentDefinition.builder("support", "1").prompt("support", "1", "You help customers.")
                        .model("m").tool("refund").build());
    }

    @Test
    void runsOnItsOwnAndRemembersAfterARestart() {
        Postgres storage = pg.storage().schema("simple_one");
        try (DurableAgents runtime = builder(storage, new Refunds()).start()) {
            assertThat(runtime.running()).isTrue();
            assertThat(await(runtime.agents().ask("support", "s1", "hello")).text()).isEqualTo("messages so far: 1");
        }
        DurableAgents again = builder(storage, new Refunds()).start();
        try {
            assertThat(await(again.agents().ask("support", "s1", "hello again")).text()).isEqualTo("messages so far: 2");
        } finally {
            again.close();
        }
        assertThat(again.running()).isFalse();
        assertThatThrownBy(() -> again.agents().ask("support", "s1", "too late")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has stopped");

        // Every table is in the library's own schema, and nothing was put in public.
        assertThat(tables("simple_one")).contains("event_journal", "snapshot", "durable_state", "durable_agents_payload",
                "durable_agents_owner");
        assertThat(tables("public")).isEmpty();
        // Closing released the lease.
        assertThat(count("SELECT count(*) FROM simple_one.durable_agents_owner")).isZero();
        assertThat(count("SELECT count(*) FROM simple_one.durable_agents_payload")).isPositive();
    }

    @Test
    void usesTheSchemaNamedDurableAgentsUnlessToldOtherwise() {
        try (DurableAgents runtime = DurableAgents.on(pg).setting("pekko.loglevel", "WARNING").modelGateway(model())
                .agent(AgentDefinition.builder("support", "1").prompt("support", "1", "You help.").model("m").build())
                .start()) {
            assertThat(await(runtime.agents().ask("support", "d1", "hello")).text()).isEqualTo("messages so far: 1");
        }
        assertThat(tables("durable_agents")).contains("event_journal", "durable_agents_owner");
    }

    @Test
    void doesNotRunUntilItIsStarted() {
        Postgres storage = pg.storage().schema("simple_two");
        try (DurableAgents runtime = builder(storage, new Refunds()).build()) {
            assertThat(runtime.running()).isFalse();
            assertThatThrownBy(() -> runtime.agents().ask("support", "s1", "hello"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("not started");
            assertThatThrownBy(() -> runtime.tasks().pending("anyone"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("not started");
            runtime.start();
            runtime.start(); // again: nothing happens
            assertThat(await(runtime.agents().ask("support", "s1", "hello")).text()).isEqualTo("messages so far: 1");
        }
    }

    @Test
    void aSecondInstanceWaitsForTheFirstAndLosesNoAnswer() throws Exception {
        Postgres storage = pg.storage().schema("simple_three");
        Refunds firstTools = new Refunds();
        DurableAgents first = builder(storage, firstTools).start();
        CompletableFuture<DurableAgents> second = null;
        try {
            await(first.agents().ask("support", "s1", "hello"));
            CompletionStage<TurnResult> refund = first.agents().ask("support", "s1", "refund my order");
            assertThat(firstTools.started.await(20, TimeUnit.SECONDS)).isTrue();

            // The new instance starts while the old one is in the middle of a refund, as in a rolling deploy.
            Refunds secondTools = new Refunds();
            secondTools.finish.countDown();
            second = CompletableFuture.supplyAsync(() -> builder(storage, secondTools).start());
            Thread.sleep(3000);
            assertThat(second).isNotDone();

            // The old one finishes its call and answers its caller.
            firstTools.finish.countDown();
            assertThat(await(refund).text()).startsWith("Done: ").contains("refunded");
            first.close();

            // The new one takes over, with the whole session and nothing left for a person to sort out.
            DurableAgents next = second.get(40, TimeUnit.SECONDS);
            assertThat(await(next.agents().ask("support", "s1", "and now?")).text()).isEqualTo("messages so far: 3");
            assertThat(await(next.tasks().pending("operator"))).isEmpty();
            assertThat(secondTools.started.getCount()).isEqualTo(1); // the refund was not made a second time
        } finally {
            first.close();
            if (second != null) second.thenAccept(DurableAgents::close).exceptionally(e -> null).get(60, TimeUnit.SECONDS);
        }
    }

    @Test
    void aSecondInstanceFailsWhenTheFirstKeepsRunning() {
        Postgres storage = pg.storage().schema("simple_four");
        try (DurableAgents first = builder(storage, new Refunds()).start()) {
            assertThatThrownBy(() -> builder(storage, new Refunds()).waitForOtherInstance(Duration.ofSeconds(2)).start())
                    .isInstanceOf(AnotherInstanceRunningException.class)
                    .hasMessageContaining("Another instance is still running on Postgres at localhost")
                    .hasMessageContaining("process " + ProcessHandle.current().pid())
                    .hasMessageContaining("waited 2 seconds")
                    .hasMessageContaining("strategy: Recreate");
            // The first one is untouched.
            assertThat(await(first.agents().ask("support", "s1", "still here?")).text()).isEqualTo("messages so far: 1");
        }
    }

    @Test
    void aLeaseLeftByACrashedInstanceRunsOut() {
        String schema = "guard_one";
        await(DurableAgentsSchema.create(pg.storage().directConnections(), schema));
        PostgresInstanceGuard.Timing quick = new PostgresInstanceGuard.Timing(Duration.ofSeconds(3), Duration.ofMillis(500),
                Duration.ofSeconds(2), Duration.ofMillis(200));
        ConnectionFactory connections = pg.storage().directConnections();
        PostgresInstanceGuard crashed = new PostgresInstanceGuard(connections, schema, "test", quick);
        crashed.acquire(Duration.ZERO);
        assertThat(crashed.held()).isTrue();
        // It does not renew any more, as after kill -9. For the test: take its row over by hand, in the past.
        AtomicReference<String> lost = new AtomicReference<>();
        crashed.onLost(lost::set);

        PostgresInstanceGuard next = new PostgresInstanceGuard(connections, schema, "test", quick);
        assertThatThrownBy(() -> next.acquire(Duration.ofMillis(300))).isInstanceOf(AnotherInstanceRunningException.class);
        // Stop the first one's renewals without releasing: its lease is now running out.
        execute("UPDATE guard_one.durable_agents_owner SET owner = 'someone-else', expires_at = now() + interval '1 second'");
        long start = System.nanoTime();
        next.acquire(Duration.ofSeconds(10));
        assertThat(next.held()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(500));
        // The first one finds out at its next renewal that the lease is no longer its own.
        waitUntil(Duration.ofSeconds(5), () -> lost.get() != null);
        assertThat(lost.get()).contains("Another instance took over");
        assertThat(crashed.held()).isFalse();
        next.release();
        assertThat(count("SELECT count(*) FROM guard_one.durable_agents_owner")).isZero();
    }

    @Test
    void anInstanceThatCannotRenewGivesUpBeforeItsLeaseRunsOut() {
        String schema = "guard_two";
        await(DurableAgentsSchema.create(pg.storage().directConnections(), schema));
        PostgresInstanceGuard.Timing quick = new PostgresInstanceGuard.Timing(Duration.ofSeconds(4), Duration.ofMillis(300),
                Duration.ofSeconds(1), Duration.ofMillis(200));
        // Connections that stop working once the lease is taken.
        ConnectionFactory real = pg.storage().directConnections();
        java.util.concurrent.atomic.AtomicBoolean broken = new java.util.concurrent.atomic.AtomicBoolean();
        ConnectionFactory flaky = new ConnectionFactory() {
            @Override
            public org.reactivestreams.Publisher<? extends io.r2dbc.spi.Connection> create() {
                return broken.get() ? reactor.core.publisher.Mono.error(new IllegalStateException("network down")) : real.create();
            }

            @Override
            public io.r2dbc.spi.ConnectionFactoryMetadata getMetadata() {
                return real.getMetadata();
            }
        };
        PostgresInstanceGuard guard = new PostgresInstanceGuard(flaky, schema, "test", quick);
        AtomicReference<String> lost = new AtomicReference<>();
        guard.onLost(lost::set);
        guard.acquire(Duration.ZERO);
        broken.set(true);
        long start = System.nanoTime();
        waitUntil(Duration.ofSeconds(5), () -> lost.get() != null);
        assertThat(lost.get()).contains("could not be renewed");
        // It gave up while its lease was still running, so nobody else could have started yet.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(count("SELECT count(*) FROM guard_two.durable_agents_owner WHERE expires_at > now()")).isEqualTo(1);
    }

    // ---- helpers ----

    static List<String> tables(String schema) {
        return await(R2dbc.withConnection(pg.storage().directConnections(), c -> Flux.from(c.createStatement(
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = $1").bind("$1", schema).execute())
                .flatMap(r -> r.map((row, meta) -> row.get(0, String.class))).collectList()));
    }

    static long count(String sql) {
        return await(R2dbc.withConnection(pg.storage().directConnections(), c -> Flux.from(c.createStatement(sql).execute())
                .flatMap(r -> r.map((row, meta) -> row.get(0, Long.class))).single()));
    }

    static void execute(String sql) {
        await(R2dbc.withConnection(pg.storage().directConnections(), c -> Flux.from(c.createStatement(sql).execute())
                .flatMap(r -> r.getRowsUpdated()).then(reactor.core.publisher.Mono.just(1))));
    }

    static <T> T await(CompletionStage<T> stage) {
        return PostgresIntegrationTest.await(stage);
    }

    static void waitUntil(Duration max, java.util.function.BooleanSupplier condition) {
        PostgresIntegrationTest.waitUntil(max, condition);
    }
}
