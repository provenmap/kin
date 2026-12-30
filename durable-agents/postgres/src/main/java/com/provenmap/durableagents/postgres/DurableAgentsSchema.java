package com.provenmap.durableagents.postgres;

import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * The tables Durable Agents needs in Postgres: the journal, snapshot and durable state tables of
 * pekko-persistence-r2dbc, the payload table, and the table of the simple start's guard. {@link #create} is safe to run on every start; production
 * set-ups can instead apply {@link #sql()} with their migration tool.
 */
public final class DurableAgentsSchema {

    private DurableAgentsSchema() {}

    /** The DDL as one script. */
    public static String sql() {
        try (InputStream in = DurableAgentsSchema.class.getResourceAsStream("/com/provenmap/durableagents/postgres/schema.sql")) {
            if (in == null) throw new IllegalStateException("schema.sql is missing from the jar");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The DDL split into statements, comments removed. */
    public static List<String> statements() {
        return split(sql());
    }

    private static List<String> split(String script) {
        StringBuilder clean = new StringBuilder();
        for (String line : script.split("\n")) {
            if (!line.strip().startsWith("--")) clean.append(line).append('\n');
        }
        List<String> out = new ArrayList<>();
        for (String s : clean.toString().split(";")) {
            if (!s.isBlank()) out.add(s.strip());
        }
        return out;
    }

    /**
     * The DDL as one script, with the tables in {@code schema}: the script creates the schema if it is missing.
     * An empty schema gives {@link #sql()}.
     */
    public static String sql(String schema) {
        if (schema == null || schema.isEmpty()) return sql();
        return "CREATE SCHEMA IF NOT EXISTS " + schema + ";\n\n" + TABLE_NAME.matcher(sql()).replaceAll("$1" + schema + ".$2");
    }

    /** {@link #sql(String)} split into statements, comments removed. */
    public static List<String> statements(String schema) {
        return split(sql(schema));
    }

    private static final java.util.regex.Pattern TABLE_NAME =
            java.util.regex.Pattern.compile("(CREATE TABLE IF NOT EXISTS\\s+|\\sON\\s+)([a-z_]+)");

    /** A table's name as SQL: with the schema in front if there is one. */
    static String qualified(String schema, String table) {
        return schema == null || schema.isEmpty() ? table : schema + "." + table;
    }

    /** Creates the tables that do not exist yet, where the connection's search path points. */
    public static CompletionStage<Void> create(ConnectionFactory factory) {
        return create(factory, "");
    }

    /**
     * Creates the schema and the tables that do not exist yet. Instances that start together take turns, so that
     * two of them cannot create the same table at once.
     */
    public static CompletionStage<Void> create(ConnectionFactory factory, String schema) {
        List<String> statements = statements(schema);
        return R2dbc.withConnection(factory, c -> Mono.from(c.beginTransaction())
                .then(Flux.from(c.createStatement("SELECT pg_advisory_xact_lock(" + LOCK_KEY + ")").execute())
                        .flatMap(r -> r.map((row, meta) -> 1)).then())
                .thenMany(Flux.fromIterable(statements)
                        .concatMap(sql -> Flux.from(c.createStatement(sql).execute()).flatMap(r -> Mono.from(r.getRowsUpdated()))))
                .then(Mono.from(c.commitTransaction()))
                .onErrorResume(e -> Mono.from(c.rollbackTransaction()).onErrorResume(x -> Mono.empty()).then(Mono.error(e)))
                .then(Mono.<Void>empty())).thenApply(x -> null);
    }

    /** The advisory lock the library takes while it creates tables: "durable" as a number. */
    static final long LOCK_KEY = 0x64757261626C65L;
}
