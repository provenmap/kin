package com.provenmap.durableagents.postgres;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.payload.PayloadStore;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.Statement;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.persistence.r2dbc.ConnectionFactoryProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The payload store on Postgres, in table {@code durable_agents_payload}. It shares the connection pool of the
 * pekko-persistence-r2dbc journal, so it needs no settings of its own.
 * Payload ids are random and payloads are never changed, so a repeated write of the same id is ignored.
 */
public final class PostgresPayloadStore implements PayloadStore {

    private final ConnectionFactory factory;
    private final String table;

    public PostgresPayloadStore(ConnectionFactory factory) {
        this(factory, "");
    }

    /** With the table in {@code schema}; an empty schema means the connection's search path. */
    public PostgresPayloadStore(ConnectionFactory factory, String schema) {
        this.factory = factory;
        this.table = DurableAgentsSchema.qualified(schema, "durable_agents_payload");
    }

    /** Uses the journal's pool, {@code pekko.persistence.r2dbc.connection-factory}. */
    public static PostgresPayloadStore forSystem(ActorSystem<?> system) {
        return new PostgresPayloadStore(ConnectionFactoryProvider.get(system)
                .connectionFactoryFor("pekko.persistence.r2dbc.connection-factory"));
    }

    public ConnectionFactory connectionFactory() {
        return factory;
    }

    @Override
    public CompletionStage<Void> putAll(Collection<Payload> payloads) {
        if (payloads.isEmpty()) return CompletableFuture.completedFuture(null);
        List<Payload> list = List.copyOf(payloads);
        return R2dbc.withConnection(factory, c -> {
            Statement st = c.createStatement("INSERT INTO " + table + " (id, subject_id, body) VALUES ($1, $2, $3::jsonb) "
                    + "ON CONFLICT (id) DO NOTHING");
            for (int i = 0; i < list.size(); i++) {
                Payload p = list.get(i);
                st.bind("$1", p.id());
                if (p.subjectId() == null) st.bindNull("$2", String.class);
                else st.bind("$2", p.subjectId());
                st.bind("$3", Json.write(p.body()));
                if (i < list.size() - 1) st.add();
            }
            return Flux.from(st.execute()).flatMap(r -> Mono.from(r.getRowsUpdated())).then(Mono.<Void>empty());
        }).thenApply(x -> null);
    }

    @Override
    public CompletionStage<Optional<JsonNode>> get(String id) {
        return getAll(List.of(id)).thenApply(m -> Optional.ofNullable(m.get(id)));
    }

    @Override
    public CompletionStage<Map<String, JsonNode>> getAll(Collection<String> ids) {
        if (ids.isEmpty()) return CompletableFuture.completedFuture(Map.of());
        String[] array = new ArrayList<>(ids).toArray(String[]::new);
        return R2dbc.withConnection(factory, c -> Flux.from(c.createStatement(
                                "SELECT id, body::text AS body FROM " + table + " WHERE id = ANY($1)")
                        .bind("$1", array).execute())
                .flatMap(r -> r.map((row, meta) -> Map.entry(row.get("id", String.class), row.get("body", String.class))))
                .collectList()
                .map(rows -> {
                    Map<String, JsonNode> out = new HashMap<>();
                    for (var e : rows) out.put(e.getKey(), Json.parse(e.getValue()));
                    return out;
                }));
    }

    @Override
    public CompletionStage<Integer> countSubject(String subjectId) {
        return R2dbc.withConnection(factory, c -> Flux.from(c.createStatement(
                                "SELECT count(*) AS n FROM " + table + " WHERE subject_id = $1")
                        .bind("$1", subjectId).execute())
                .flatMap(r -> Mono.from(r.map((row, meta) -> row.get("n", Long.class))))
                .reduce(0L, Long::sum)
                .map(Long::intValue));
    }

    @Override
    public CompletionStage<Integer> eraseSubject(String subjectId) {
        return R2dbc.withConnection(factory, c -> Flux.from(c.createStatement(
                                "DELETE FROM " + table + " WHERE subject_id = $1")
                        .bind("$1", subjectId).execute())
                .flatMap(r -> Mono.from(r.getRowsUpdated()))
                .reduce(0L, Long::sum)
                .map(Long::intValue));
    }
}
