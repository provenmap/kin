package com.provenmap.durableagents.replay;

import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.javadsl.Adapter;
import org.apache.pekko.persistence.query.EventEnvelope;
import org.apache.pekko.persistence.query.PersistenceQuery;
import org.apache.pekko.persistence.query.javadsl.CurrentEventsByPersistenceIdQuery;
import org.apache.pekko.persistence.query.javadsl.ReadJournal;
import org.apache.pekko.stream.javadsl.Sink;

import java.util.List;
import java.util.concurrent.CompletionStage;

/** Reads an entity's recorded events through Pekko Persistence Query; the plugin is {@code durable-agents.query-plugin-id}. */
public final class JournalReader {

    private final ActorSystem<?> system;
    private final CurrentEventsByPersistenceIdQuery query;
    private final ReadJournal journal;

    public JournalReader(ActorSystem<?> system) {
        this.system = system;
        String pluginId = system.settings().config().getString("durable-agents.query-plugin-id");
        ReadJournal rj = PersistenceQuery.get(Adapter.toClassic(system)).getReadJournalFor(ReadJournal.class, pluginId);
        if (!(rj instanceof CurrentEventsByPersistenceIdQuery q)) {
            throw new IllegalStateException("Read journal " + pluginId + " cannot read events by persistence id");
        }
        this.query = q;
        this.journal = rj;
    }

    /**
     * Up to {@code max} persistence ids in the journal, when the read journal can list them (the r2dbc one can,
     * the in-memory test journal cannot: then the list is empty).
     */
    public CompletionStage<List<String>> persistenceIds(int max) {
        if (journal instanceof org.apache.pekko.persistence.query.javadsl.CurrentPersistenceIdsQuery p) {
            return p.currentPersistenceIds().take(max).runWith(Sink.seq(), system);
        }
        return java.util.concurrent.CompletableFuture.completedFuture(List.of());
    }

    public CompletionStage<List<Object>> events(String persistenceId) {
        return query.currentEventsByPersistenceId(persistenceId, 0L, Long.MAX_VALUE)
                .map(EventEnvelope::event)
                .runWith(Sink.seq(), system);
    }
}
