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
public final class DevPostgres implements AutoCloseable {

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

    /** Journal and query settings for this server (database postgres, user postgres). */
    public Config config() {
        return PostgresConfig.forDatabase("localhost", pg.getPort(), "postgres", "postgres", "postgres");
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
