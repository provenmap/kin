package com.provenmap.durableagents.postgres;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Settings that point the journal, snapshot store, durable state store and journal queries at Postgres through
 * pekko-persistence-r2dbc. Put the returned config in front of the application's own:
 * {@code PostgresConfig.forDatabase(...).withFallback(ConfigFactory.load())}.
 *
 * <p>The password is read from the {@code DURABLE_AGENTS_DB_PASSWORD} environment variable or passed in by the caller;
 * this class never logs it.
 */
public final class PostgresConfig {

    private PostgresConfig() {}

    public static Config forDatabase(String host, int port, String database, String user, String password) {
        String base = """
                pekko.persistence.journal.plugin = "pekko.persistence.r2dbc.journal"
                pekko.persistence.snapshot-store.plugin = "pekko.persistence.r2dbc.snapshot"
                pekko.persistence.state.plugin = "pekko.persistence.r2dbc.state"
                durable-agents.query-plugin-id = "pekko.persistence.r2dbc.query"
                """;
        return ConfigFactory.parseString(base)
                .withValue("pekko.persistence.r2dbc.connection-factory.host", ConfigValueFactory.fromAnyRef(host))
                .withValue("pekko.persistence.r2dbc.connection-factory.port", ConfigValueFactory.fromAnyRef(port))
                .withValue("pekko.persistence.r2dbc.connection-factory.database", ConfigValueFactory.fromAnyRef(database))
                .withValue("pekko.persistence.r2dbc.connection-factory.user", ConfigValueFactory.fromAnyRef(user))
                .withValue("pekko.persistence.r2dbc.connection-factory.password", ConfigValueFactory.fromAnyRef(password));
    }

    /** Reads DURABLE_AGENTS_DB_HOST, _PORT, _NAME, _USER and _PASSWORD, with local defaults for development. */
    public static Config fromEnvironment() {
        return forDatabase(env("DURABLE_AGENTS_DB_HOST", "localhost"), Integer.parseInt(env("DURABLE_AGENTS_DB_PORT", "5432")),
                env("DURABLE_AGENTS_DB_NAME", "postgres"), env("DURABLE_AGENTS_DB_USER", "postgres"),
                env("DURABLE_AGENTS_DB_PASSWORD", "postgres"));
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
