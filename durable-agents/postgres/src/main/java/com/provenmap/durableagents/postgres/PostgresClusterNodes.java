package com.provenmap.durableagents.postgres;

import com.provenmap.durableagents.storage.AnotherInstanceRunningException;
import com.provenmap.durableagents.storage.ClusterNodes;
import io.r2dbc.spi.ConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The nodes of a simple start with clustering, in table {@code durable_agents_node}. A node's row counts while its
 * heartbeat is younger than 30 seconds; it is written every 5. A node that has not managed to write it for 20
 * seconds reports itself lost, before the others stop counting it.
 */
final class PostgresClusterNodes implements ClusterNodes {

    private static final Logger log = LoggerFactory.getLogger(PostgresClusterNodes.class);

    private final ConnectionFactory factory;
    private final String table;
    private final String ownerTable;
    private final String database;
    private final PostgresInstanceGuard.Timing timing;
    private final String nodeId = UUID.randomUUID().toString();
    private final AtomicBoolean lostReported = new AtomicBoolean();
    private volatile Consumer<String> onLost = reason -> { };
    private volatile String address;
    private volatile long lastBeatNanos;
    private ScheduledExecutorService beater;

    PostgresClusterNodes(ConnectionFactory factory, String schema, String database, PostgresInstanceGuard.Timing timing) {
        this.factory = factory;
        this.table = DurableAgentsSchema.qualified(schema, "durable_agents_node");
        this.ownerTable = DurableAgentsSchema.qualified(schema, "durable_agents_owner");
        this.database = database;
        this.timing = timing;
    }

    private String stale() {
        return "now() - interval '" + timing.lease().toMillis() + " milliseconds'";
    }

    @Override
    public void onLost(Consumer<String> listener) {
        this.onLost = listener;
    }

    /** What the registration found: the single instance in the way, or the live nodes. */
    private record Found(String single, List<String> nodes) {}

    @Override
    public synchronized List<String> register(String self, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        boolean said = false;
        while (true) {
            long before = System.nanoTime();
            Found found = block(R2dbc.locked(factory, c -> Flux.from(c.createStatement(
                            "SELECT holder FROM " + ownerTable + " WHERE id = 1 AND expires_at > now()").execute())
                    .flatMap(r -> r.map((row, meta) -> row.get(0, String.class))).collectList()
                    .flatMap(single -> {
                        if (!single.isEmpty()) return Mono.just(new Found(single.get(0), List.of()));
                        // Rows of nodes that are gone, and an old row of this address, make way.
                        return Flux.from(c.createStatement("DELETE FROM " + table + " WHERE heartbeat_at < " + stale()
                                        + " OR address = $1").bind("$1", self).execute())
                                .flatMap(r -> Mono.from(r.getRowsUpdated())).then()
                                .then(Flux.from(c.createStatement("INSERT INTO " + table + " (address, node_id, holder, "
                                                + "registered_at, heartbeat_at) VALUES ($1, $2, $3, clock_timestamp(), now())")
                                        .bind("$1", self).bind("$2", nodeId).bind("$3", PostgresInstanceGuard.describeSelf()).execute())
                                        .flatMap(r -> Mono.from(r.getRowsUpdated())).then())
                                .then(liveNodes(c)).map(nodes -> new Found(null, nodes));
                    })));
            if (found.single() == null) {
                address = self;
                lastBeatNanos = before;
                startBeating();
                return found.nodes();
            }
            if (System.nanoTime() >= deadline) {
                throw new AnotherInstanceRunningException(found.single(), "An instance without clustering is still running on "
                        + database + ": " + found.single() + ". This one has clustering on and waited "
                        + wait.toSeconds() + " seconds for it to stop. Every instance on a database must have "
                        + "clustering on, or none. Stop the other one, then start the instances with clustering on");
            }
            if (!said) {
                said = true;
                log.info("An instance without clustering is running on {}: {}. Waiting up to {} seconds for it to stop",
                        database, found.single(), wait.toSeconds());
            }
            try {
                Thread.sleep(Math.min(timing.retryEvery().toMillis(), Math.max(1, (deadline - System.nanoTime()) / 1_000_000)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for another instance to stop", e);
            }
        }
    }

    private Mono<List<String>> liveNodes(io.r2dbc.spi.Connection c) {
        return Flux.from(c.createStatement("SELECT address FROM " + table + " WHERE heartbeat_at >= " + stale()
                        + " ORDER BY registered_at, address").execute())
                .flatMap(r -> r.map((row, meta) -> row.get(0, String.class))).collectList();
    }

    @Override
    public List<String> live() {
        return block(R2dbc.withConnection(factory, this::liveNodes));
    }

    private void startBeating() {
        beater = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "durable-agents-node-heartbeat");
            t.setDaemon(true);
            return t;
        });
        long every = timing.renewEvery().toMillis();
        beater.scheduleWithFixedDelay(this::beat, every, every, TimeUnit.MILLISECONDS);
    }

    private void beat() {
        String self = address;
        if (self == null) return;
        long before = System.nanoTime();
        try {
            long rows = block(R2dbc.withConnection(factory, c -> Flux.from(c.createStatement("UPDATE " + table
                            + " SET heartbeat_at = now() WHERE address = $1 AND node_id = $2").bind("$1", self).bind("$2", nodeId).execute())
                    .flatMap(r -> Mono.from(r.getRowsUpdated())).reduce(0L, Long::sum)));
            if (rows == 1) {
                lastBeatNanos = before;
                return;
            }
            lost("This node's row in " + database + " is gone: the other nodes counted it as stopped. It was probably "
                    + "paused for longer than " + timing.lease().toSeconds() + " seconds");
            return;
        } catch (RuntimeException e) {
            log.warn("Could not write this node's heartbeat to {}: {}", database, e.toString());
        }
        if (System.nanoTime() - lastBeatNanos > timing.giveUpAfter().toNanos()) {
            lost("This node's heartbeat could not be written to " + database + " for " + timing.giveUpAfter().toSeconds()
                    + " seconds, so the other nodes will soon count it as stopped");
        }
    }

    private void lost(String reason) {
        address = null;
        ScheduledExecutorService b = beater;
        if (b != null) b.shutdown();
        if (lostReported.compareAndSet(false, true)) onLost.accept(reason);
    }

    @Override
    public synchronized void leave() {
        ScheduledExecutorService b = beater;
        if (b != null) b.shutdownNow();
        String self = address;
        address = null;
        lostReported.set(true);
        if (self == null) return;
        try {
            block(R2dbc.withConnection(factory, c -> Flux.from(c.createStatement("DELETE FROM " + table
                            + " WHERE address = $1 AND node_id = $2").bind("$1", self).bind("$2", nodeId).execute())
                    .flatMap(r -> Mono.from(r.getRowsUpdated())).reduce(0L, Long::sum)));
        } catch (RuntimeException e) {
            log.warn("Could not remove this node's row from {}; it stops counting within {} seconds: {}", database,
                    timing.lease().toSeconds(), e.toString());
        }
    }

    private <T> T block(CompletableFuture<T> f) {
        long limit = Math.max(500, Math.min(4000, timing.renewEvery().toMillis()));
        try {
            return f.get(limit, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException(String.valueOf(cause.getMessage()), cause);
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            throw new IllegalStateException("The database did not answer within " + limit + " ms", e);
        }
    }
}
