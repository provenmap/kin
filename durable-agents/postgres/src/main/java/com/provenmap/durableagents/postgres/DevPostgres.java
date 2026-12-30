package com.provenmap.durableagents.postgres;

import com.typesafe.config.Config;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/**
 * A Postgres server started from the JVM, for demos and tests on a machine without Docker or a database.
 * It needs {@code io.zonky.test:embedded-postgres} and the Postgres JDBC driver at runtime.
 * Not for production.
 *
 * <p>With a data directory, the data survives restarts, so a demo can stop the JVM and show that sessions and
 * workflows carry on from the journal.
 */
public final class DevPostgres implements AutoCloseable, com.provenmap.durableagents.storage.Storage {

    private final EmbeddedPostgres pg;

    private DevPostgres(EmbeddedPostgres pg) {
        this.pg = pg;
    }

    /** Starts a server on a free port with a fresh, temporary data directory. */
    public static DevPostgres startTemporary() {
        try {
            return new DevPostgres(EmbeddedPostgres.builder().start());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start the embedded Postgres", e);
        }
    }

    /** Starts a server on {@code port} that keeps its data in {@code dataDir} between runs. */
    public static DevPostgres start(Path dataDir, int port) {
        try {
            return new DevPostgres(EmbeddedPostgres.builder()
                    .setDataDirectory(dataDir)
                    .setCleanDataDirectory(false)
                    .setPort(port)
                    .start());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start the embedded Postgres in " + dataDir, e);
        }
    }

    public int port() {
        return pg.getPort();
    }

    /** Journal and query settings for this server (database postgres, user postgres), for an actor system of the application's own. */
    public Config config() {
        return PostgresConfig.forDatabase("localhost", pg.getPort(), "postgres", "postgres", "postgres");
    }

    /**
     * This server for the simple start: {@code DurableAgents.on(devPostgres)} does the same as
     * {@code DurableAgents.on(devPostgres.storage())}. Closing the runtime does not stop the server.
     */
    public Postgres storage() {
        return Postgres.at("jdbc:postgresql://localhost:" + pg.getPort() + "/postgres", "postgres", "postgres");
    }

    @Override
    public Config settings() {
        return storage().settings();
    }

    @Override
    public com.provenmap.durableagents.payload.PayloadStore payloadStore(org.apache.pekko.actor.typed.ActorSystem<?> system) {
        return storage().payloadStore(system);
    }

    @Override
    public java.util.concurrent.CompletionStage<Void> createTables(org.apache.pekko.actor.typed.ActorSystem<?> system) {
        return storage().createTables(system);
    }

    @Override
    public com.provenmap.durableagents.storage.InstanceGuard guard(org.apache.pekko.actor.typed.ActorSystem<?> system) {
        return storage().guard(system);
    }

    @Override
    public com.provenmap.durableagents.storage.ClusterNodes clusterNodes(org.apache.pekko.actor.typed.ActorSystem<?> system) {
        return storage().clusterNodes(system);
    }

    @Override
    public String describe() {
        return "the embedded " + storage().describe();
    }

    @Override
    public void close() {
        try {
            pg.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
