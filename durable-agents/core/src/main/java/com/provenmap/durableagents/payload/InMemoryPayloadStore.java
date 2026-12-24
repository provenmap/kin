package com.provenmap.durableagents.payload;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/** Payload store for one JVM: tests, quick starts and single-node demos without a database. */
public final class InMemoryPayloadStore implements PayloadStore {

    private record Row(String subjectId, JsonNode body) {}

    private final Map<String, Row> rows = new ConcurrentHashMap<>();

    @Override
    public CompletionStage<Void> putAll(Collection<Payload> payloads) {
        for (Payload p : payloads) rows.putIfAbsent(p.id(), new Row(p.subjectId(), p.body().deepCopy()));
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<Optional<JsonNode>> get(String id) {
        Row r = rows.get(id);
        return CompletableFuture.completedFuture(r == null ? Optional.empty() : Optional.of(r.body.deepCopy()));
    }

    @Override
    public CompletionStage<Map<String, JsonNode>> getAll(Collection<String> ids) {
        Map<String, JsonNode> out = new HashMap<>();
        for (String id : ids) {
            Row r = rows.get(id);
            if (r != null) out.put(id, r.body.deepCopy());
        }
        return CompletableFuture.completedFuture(out);
    }

    @Override
    public CompletionStage<Integer> eraseSubject(String subjectId) {
        int[] n = {0};
        rows.entrySet().removeIf(e -> {
            boolean match = Objects.equals(e.getValue().subjectId, subjectId);
            if (match) n[0]++;
            return match;
        });
        return CompletableFuture.completedFuture(n[0]);
    }

    @Override
    public CompletionStage<Integer> countSubject(String subjectId) {
        return CompletableFuture.completedFuture((int) rows.values().stream()
                .filter(r -> Objects.equals(r.subjectId, subjectId)).count());
    }

    public int size() {
        return rows.size();
    }
}
