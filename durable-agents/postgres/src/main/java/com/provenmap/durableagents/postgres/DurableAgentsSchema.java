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
 * pekko-persistence-r2dbc, and the payload table. {@link #create} is safe to run on every start; production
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
        StringBuilder clean = new StringBuilder();
        for (String line : sql().split("\n")) {
            if (!line.strip().startsWith("--")) clean.append(line).append('\n');
        }
        List<String> out = new ArrayList<>();
        for (String s : clean.toString().split(";")) {
            if (!s.isBlank()) out.add(s.strip());
        }
        return out;
    }

    /** Creates the tables that do not exist yet. */
    public static CompletionStage<Void> create(ConnectionFactory factory) {
        return R2dbc.withConnection(factory, c -> Flux.fromIterable(statements())
                .concatMap(sql -> Flux.from(c.createStatement(sql).execute()).flatMap(r -> Mono.from(r.getRowsUpdated())))
                .then(Mono.<Void>empty())).thenApply(x -> null);
    }
}
