package com.provenmap.durableagents.postgres;

import com.provenmap.durableagents.payload.PayloadStore;
import com.provenmap.durableagents.storage.InstanceGuard;
import com.provenmap.durableagents.storage.Storage;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigValueFactory;
import io.r2dbc.postgresql.PostgresqlConnectionConfiguration;
import io.r2dbc.postgresql.PostgresqlConnectionFactory;
import io.r2dbc.postgresql.client.SSLMode;
import io.r2dbc.spi.ConnectionFactory;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.persistence.r2dbc.ConnectionFactoryProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Pattern;

/**
 * A Postgres database for the simple start: {@code DurableAgents.on(Postgres.at(url, user, password))}.
 *
 * <p>The library keeps its tables in a schema of their own, {@code durable_agents} unless {@link #schema} names
 * another, so that they cannot clash with the application's tables or get in the way of its migration tool. The
 * tables are created at start unless {@link #createTables} turns that off.
 *
 * <p>The library opens its own connection pool to the database, of at most {@link #poolMaxSize} connections, and
 * one more connection at a time for the guard that lets one instance run.
 */
public final class Postgres implements Storage {

    /** The schema the simple start keeps its tables in. */
    public static final String DEFAULT_SCHEMA = "durable_agents";

    private static final Logger log = LoggerFactory.getLogger(Postgres.class);
    private static final Pattern SCHEMA_NAME = Pattern.compile("[a-z_][a-z0-9_]*");

    private final String host;
    private final int port;
    private final String database;
    private final String user;
    private final String password;
    private final String sslMode;
    private final String sslRootCert;
    private final String currentSchema;
    private final String schema;
    private final boolean createTables;
    private final int poolMaxSize;

    private Postgres(String host, int port, String database, String user, String password, String sslMode,
                     String sslRootCert, String currentSchema, String schema, boolean createTables, int poolMaxSize) {
        this.host = host;
        this.port = port;
        this.database = database;
        this.user = user;
        this.password = password;
        this.sslMode = sslMode;
        this.sslRootCert = sslRootCert;
        this.currentSchema = currentSchema;
        this.schema = schema;
        this.createTables = createTables;
        this.poolMaxSize = poolMaxSize;
    }

    /**
     * The database at a {@code jdbc:postgresql://host:port/database} or {@code r2dbc:postgresql://...} address.
     *
     * <p>Of the address's parameters, {@code sslmode}, {@code sslrootcert} and {@code currentSchema} are carried
     * over to the library's connections, and {@code ssl=true} is read as {@code sslmode=verify-full}, as the JDBC
     * driver reads it. Any other parameter is not used, and a warning names it. An address with several hosts is
     * refused. The password is never logged.
     *
     * @param user     the database user; if null, the address's {@code user} parameter
     * @param password the password; if null, the address's {@code password} parameter, or none
     */
    public static Postgres at(String url, String user, String password) {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("The database address is empty");
        String rest;
        if (url.startsWith("jdbc:postgresql://")) rest = url.substring("jdbc:postgresql://".length());
        else if (url.startsWith("r2dbc:postgresql://")) rest = url.substring("r2dbc:postgresql://".length());
        else if (url.startsWith("r2dbc:postgres://")) rest = url.substring("r2dbc:postgres://".length());
        else {
            throw new IllegalArgumentException("The database address must start with jdbc:postgresql:// or "
                    + "r2dbc:postgresql://, but it starts with \"" + scheme(url) + "\". Durable Agents runs on Postgres only");
        }
        String query = "";
        int q = rest.indexOf('?');
        if (q >= 0) {
            query = rest.substring(q + 1);
            rest = rest.substring(0, q);
        }
        String authority = rest;
        String db = null;
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            authority = rest.substring(0, slash);
            db = decode(rest.substring(slash + 1));
        }
        // An R2DBC address may carry the user before the host. Its password, if any, is read and never shown.
        String urlUser = null;
        String urlPassword = null;
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            String userInfo = authority.substring(0, at);
            authority = authority.substring(at + 1);
            int colon = userInfo.indexOf(':');
            urlUser = decode(colon >= 0 ? userInfo.substring(0, colon) : userInfo);
            if (colon >= 0) urlPassword = decode(userInfo.substring(colon + 1));
        }
        if (authority.contains(",")) {
            throw new IllegalArgumentException("The database address names several hosts (" + authority + "). "
                    + "Durable Agents connects to one host; use the address of the primary, or of a proxy in front of it");
        }
        String h = authority;
        int p = 5432;
        int colon = authority.lastIndexOf(':');
        if (colon >= 0 && authority.indexOf(']') < colon) {
            h = authority.substring(0, colon);
            try {
                p = Integer.parseInt(authority.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("The database address has a port that is not a number: " + authority);
            }
        }
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.isEmpty()) h = "localhost";

        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            params.put(decode(eq >= 0 ? pair.substring(0, eq) : pair), eq >= 0 ? decode(pair.substring(eq + 1)) : "");
        }
        String mode = take(params, "sslmode", "sslMode");
        String rootCert = take(params, "sslrootcert", "sslRootCert");
        String current = take(params, "currentSchema", "schema");
        String ssl = take(params, "ssl");
        if (mode == null && ssl != null && !ssl.equalsIgnoreCase("false")) mode = "verify-full";
        if (mode != null) {
            try {
                SSLMode.fromValue(mode);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("The database address has sslmode=" + mode + ", which Postgres does not know");
            }
        }
        String paramUser = take(params, "user");
        String paramPassword = take(params, "password");
        if (!params.isEmpty()) {
            // Names only: a value could be a secret.
            log.warn("These parameters of the database address are not used by Durable Agents: {}. Its own connections "
                    + "use the host, port, database, sslmode, sslrootcert and currentSchema", params.keySet());
        }
        String u = user != null ? user : paramUser != null ? paramUser : urlUser;
        if (u == null || u.isBlank()) throw new IllegalArgumentException("No database user was given");
        String pw = password != null ? password : paramPassword != null ? paramPassword : urlPassword;
        if (db == null || db.isEmpty()) db = u;
        return new Postgres(h, p, db, u, pw == null ? "" : pw, mode, rootCert, current, DEFAULT_SCHEMA, true, 10);
    }

    private static String scheme(String url) {
        int i = url.indexOf("://");
        return i < 0 ? url.substring(0, Math.min(url.length(), 20)) : url.substring(0, i + 3);
    }

    private static String take(Map<String, String> params, String... names) {
        String found = null;
        for (String n : names) {
            String v = params.remove(n);
            if (found == null && v != null && !v.isBlank()) found = v;
        }
        return found;
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    /**
     * The Postgres schema for the library's tables. It is created if it is missing. An empty name puts the tables
     * where the connection's search path points, which is {@code public} unless the address sets
     * {@code currentSchema}; that is where {@code DurableAgents.builder(system)} installations have them.
     */
    public Postgres schema(String name) {
        String n = name == null ? "" : name;
        if (!n.isEmpty() && !SCHEMA_NAME.matcher(n).matches()) {
            throw new IllegalArgumentException("The schema name \"" + n + "\" must be lower-case letters, digits and "
                    + "underscores, and must not start with a digit");
        }
        return new Postgres(host, port, database, user, password, sslMode, sslRootCert, currentSchema, n, createTables, poolMaxSize);
    }

    /** Whether the runtime creates missing tables when it starts. Turn it off when a migration tool applies {@link DurableAgentsSchema#sql(String)}. */
    public Postgres createTables(boolean create) {
        return new Postgres(host, port, database, user, password, sslMode, sslRootCert, currentSchema, schema, create, poolMaxSize);
    }

    /** The most connections the library's pool opens. 10 unless set. */
    public Postgres poolMaxSize(int max) {
        if (max < 1) throw new IllegalArgumentException("The pool needs at least one connection");
        return new Postgres(host, port, database, user, password, sslMode, sslRootCert, currentSchema, schema, createTables, max);
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String database() {
        return database;
    }

    public String user() {
        return user;
    }

    /** The schema of the library's tables; empty if they are on the search path. */
    public String schema() {
        return schema;
    }

    @Override
    public Config settings() {
        Config c = PostgresConfig.forDatabase(host, port, database, user, password)
                .withValue("pekko.persistence.r2dbc.schema", ConfigValueFactory.fromAnyRef(schema))
                .withValue("pekko.persistence.r2dbc.connection-factory.max-size", ConfigValueFactory.fromAnyRef(poolMaxSize))
                .withValue("pekko.persistence.r2dbc.connection-factory.initial-size", ConfigValueFactory.fromAnyRef(Math.min(2, poolMaxSize)))
                .withValue("pekko.persistence.r2dbc.connection-factory.ssl.enabled",
                        ConfigValueFactory.fromAnyRef(sslMode != null && !sslMode.equals("disable")))
                .withValue("pekko.persistence.r2dbc.connection-factory.ssl.mode", ConfigValueFactory.fromAnyRef(sslMode == null ? "" : sslMode))
                .withValue("pekko.persistence.r2dbc.connection-factory.ssl.root-cert",
                        ConfigValueFactory.fromAnyRef(sslRootCert == null ? "" : sslRootCert))
                .withValue("durable-agents.postgres.current-schema", ConfigValueFactory.fromAnyRef(currentSchema == null ? "" : currentSchema));
        if (currentSchema != null) {
            c = c.withValue("pekko.persistence.r2dbc.connection-factory.connection-factory-options-customizer",
                    ConfigValueFactory.fromAnyRef(CurrentSchemaCustomizer.class.getName()));
        }
        return c;
    }

    /** The library's connection pool on this actor system: the one the journal uses. */
    public ConnectionFactory connectionFactory(ActorSystem<?> system) {
        return ConnectionFactoryProvider.get(system).connectionFactoryFor("pekko.persistence.r2dbc.connection-factory");
    }

    @Override
    public PayloadStore payloadStore(ActorSystem<?> system) {
        return new PostgresPayloadStore(connectionFactory(system), schema);
    }

    @Override
    public CompletionStage<Void> createTables(ActorSystem<?> system) {
        if (!createTables) return CompletableFuture.completedFuture(null);
        return DurableAgentsSchema.create(connectionFactory(system), schema);
    }

    @Override
    public InstanceGuard guard(ActorSystem<?> system) {
        return new PostgresInstanceGuard(directConnections(), schema, describe(), PostgresInstanceGuard.Timing.DEFAULT);
    }

    @Override
    public com.provenmap.durableagents.storage.ClusterNodes clusterNodes(ActorSystem<?> system) {
        return new PostgresClusterNodes(directConnections(), schema, describe(), PostgresInstanceGuard.Timing.DEFAULT);
    }

    /**
     * Connections outside the pool, for the guard: a lease must still be renewed when every pooled connection is
     * busy.
     */
    ConnectionFactory directConnections() {
        PostgresqlConnectionConfiguration.Builder b = PostgresqlConnectionConfiguration.builder()
                .host(host).port(port).database(database).username(user).password(password)
                .applicationName("durable-agents-guard")
                .connectTimeout(Duration.ofSeconds(3));
        if (sslMode != null) b.sslMode(SSLMode.fromValue(sslMode));
        if (sslRootCert != null) b.sslRootCert(sslRootCert);
        if (currentSchema != null) b.schema(currentSchema);
        return new PostgresqlConnectionFactory(b.build());
    }

    @Override
    public String describe() {
        List<String> parts = new ArrayList<>();
        parts.add("Postgres at " + host + ":" + port + "/" + database);
        if (!schema.isEmpty()) parts.add("schema " + schema);
        return String.join(", ", parts);
    }

    /** The address without the user and the password. */
    @Override
    public String toString() {
        return describe();
    }
}
