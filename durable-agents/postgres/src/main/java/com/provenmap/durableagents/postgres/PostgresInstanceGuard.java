package com.provenmap.durableagents.postgres;

import com.provenmap.durableagents.storage.AnotherInstanceRunningException;
import com.provenmap.durableagents.storage.InstanceGuard;
import io.r2dbc.spi.ConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The simple start's guard on Postgres: one row in {@code durable_agents_owner} names the instance that runs and
 * until when. The times are the database's, so the clocks of the instances do not matter.
 *
 * <p>An instance renews its lease every 5 seconds for 30 more. If it has not managed to for 20 seconds it reports
 * the lease lost, 10 seconds before another instance can take it.
 */
final class PostgresInstanceGuard implements InstanceGuard {

    /** How long a lease runs, how often it is renewed, and after how long without a renewal the holder gives up. */
    record Timing(Duration lease, Duration renewEvery, Duration giveUpAfter, Duration retryEvery) {
        static final Timing DEFAULT = new Timing(Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(20),
                Duration.ofSeconds(1));

        Timing {
            if (giveUpAfter.compareTo(lease) >= 0) throw new IllegalArgumentException("giveUpAfter must be shorter than the lease");
        }
    }

    private static final Logger log = LoggerFactory.getLogger(PostgresInstanceGuard.class);

    private final ConnectionFactory factory;
    private final String table;
    private final String nodeTable;
    private final String database;
    private final Timing timing;
    private final String owner = UUID.randomUUID().toString();
    private final String holder = describeSelf();
    private final AtomicBoolean lostReported = new AtomicBoolean();
    private volatile Consumer<String> onLost = reason -> { };
    private volatile boolean held;
    private volatile long lastRenewedNanos;
    private ScheduledExecutorService renewer;

    PostgresInstanceGuard(ConnectionFactory factory, String schema, String database, Timing timing) {
        this.factory = factory;
        this.table = DurableAgentsSchema.qualified(schema, "durable_agents_owner");
        this.nodeTable = DurableAgentsSchema.qualified(schema, "durable_agents_node");
        this.database = database;
        this.timing = timing;
    }

    static String describeSelf() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown host";
        }
        return "process " + ProcessHandle.current().pid() + " on " + host + ", started "
                + Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()).truncatedTo(ChronoUnit.SECONDS);
    }

    @Override
    public void onLost(Consumer<String> listener) {
        this.onLost = listener;
    }

    @Override
    public boolean held() {
        return held;
    }

    @Override
    public synchronized void acquire(Duration wait) {
        if (held) return;
        long deadline = System.nanoTime() + wait.toNanos();
        boolean said = false;
        while (true) {
            long before = System.nanoTime();
            Optional<String> other;
            RuntimeException failure = null;
            try {
                if (take()) {
                    lastRenewedNanos = before;
                    held = true;
                    startRenewing();
                    if (said) log.info("The other instance has stopped. This one now runs on {}", database);
                    return;
                }
                other = currentHolder();
            } catch (RuntimeException e) {
                failure = e;
                other = Optional.empty();
            }
            if (System.nanoTime() >= deadline) {
                if (failure != null) {
                    throw new IllegalStateException("Could not take the lease on " + database + ": " + failure.getMessage()
                            + ". If the runtime does not create its tables, check that table " + table + " exists", failure);
                }
                String who = other.orElse("an instance that has just stopped");
                throw new AnotherInstanceRunningException(who, "Another instance is still running on " + database + ": "
                        + who + ". This one waited " + words(wait) + " for it to stop. The simple start runs one "
                        + "instance at a time on a database, so stop the other one first. When deploying, stop the "
                        + "old instance before starting the new one (on Kubernetes, strategy: Recreate)");
            }
            if (!said && failure == null) {
                said = true;
                log.info("Another instance is running on {}: {}. Waiting up to {} for it to stop", database,
                        other.orElse("unknown"), words(wait));
            } else if (failure != null) {
                log.warn("Could not take the lease on {}, trying again: {}", database, failure.toString());
            }
            sleep(Math.min(timing.retryEvery().toMillis(), Math.max(1, (deadline - System.nanoTime()) / 1_000_000)));
        }
    }

    private static String words(Duration d) {
        return d.toMillis() % 1000 == 0 ? d.toSeconds() + " seconds" : d.toMillis() + " ms";
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for another instance to stop", e);
        }
    }

    private void startRenewing() {
        renewer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "durable-agents-lease");
            t.setDaemon(true);
            return t;
        });
        long every = timing.renewEvery().toMillis();
        renewer.scheduleWithFixedDelay(this::renew, every, every, TimeUnit.MILLISECONDS);
    }

    private void renew() {
        if (!held) return;
        long before = System.nanoTime();
        try {
            if (update("UPDATE " + table + " SET expires_at = now() + " + interval() + " WHERE id = 1 AND owner = $1") == 1) {
                lastRenewedNanos = before;
                return;
            }
            lost("Another instance took over " + database + " while this one was running. This one was probably "
                    + "paused for longer than its lease of " + words(timing.lease()));
            return;
        } catch (RuntimeException e) {
            log.warn("Could not renew the lease on {}: {}", database, e.toString());
        }
        if (System.nanoTime() - lastRenewedNanos > timing.giveUpAfter().toNanos()) {
            lost("The lease on " + database + " could not be renewed for " + words(timing.giveUpAfter())
                    + ", so another instance may take over soon");
        }
    }

    private void lost(String reason) {
        held = false;
        ScheduledExecutorService r = renewer;
        if (r != null) r.shutdown();
        if (lostReported.compareAndSet(false, true)) onLost.accept(reason);
    }

    @Override
    public synchronized void release() {
        ScheduledExecutorService r = renewer;
        if (r != null) r.shutdownNow();
        boolean was = held;
        held = false;
        lostReported.set(true);
        if (!was) return;
        try {
            update("DELETE FROM " + table + " WHERE id = 1 AND owner = $1");
        } catch (RuntimeException e) {
            log.warn("Could not release the lease on {}; it runs out by itself within {}: {}", database,
                    words(timing.lease()), e.toString());
        }
    }

    private String interval() {
        return "interval '" + timing.lease().toMillis() + " milliseconds'";
    }

    /** Takes the lease if nobody holds one that is still running, and no cluster of instances is running. */
    private boolean take() {
        return block(R2dbc.locked(factory, c -> Flux.from(c.createStatement(
                        "INSERT INTO " + table + " AS o (id, owner, holder, expires_at) SELECT 1, $1, $2, now() + " + interval()
                                + " WHERE NOT EXISTS (SELECT 1 FROM " + nodeTable + " WHERE heartbeat_at > now() - " + interval() + ") "
                                + "ON CONFLICT (id) DO UPDATE SET owner = EXCLUDED.owner, holder = EXCLUDED.holder, "
                                + "expires_at = EXCLUDED.expires_at WHERE o.expires_at < now() OR o.owner = EXCLUDED.owner")
                .bind("$1", owner).bind("$2", holder).execute())
                .flatMap(r -> Mono.from(r.getRowsUpdated())).reduce(0L, Long::sum))) == 1;
    }

    /** Who is in the way: the instance with the lease, or the nodes of a cluster. */
    private Optional<String> currentHolder() {
        return block(R2dbc.withConnection(factory, c -> Flux.from(c.createStatement(
                        "SELECT holder FROM " + table + " WHERE id = 1 AND expires_at > now() UNION ALL "
                                + "SELECT 'a cluster node, ' || holder || ' (this instance has clustering off; every "
                                + "instance on a database must have it on, or none)' FROM " + nodeTable
                                + " WHERE heartbeat_at > now() - " + interval()).execute())
                .flatMap(r -> r.map((row, meta) -> row.get(0, String.class)))
                .collectList().map(rows -> rows.isEmpty() ? Optional.<String>empty() : Optional.of(rows.get(0)))));
    }

    private long update(String sql) {
        return block(R2dbc.withConnection(factory, c -> Flux.from(c.createStatement(sql).bind("$1", owner).execute())
                .flatMap(r -> Mono.from(r.getRowsUpdated())).reduce(0L, Long::sum)));
    }

    /** No call to the database may take longer than a renewal interval. */
    private <T> T block(java.util.concurrent.CompletableFuture<T> f) {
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
