package com.provenmap.durableagents.storage;

import com.provenmap.durableagents.payload.PayloadStore;
import com.typesafe.config.Config;
import org.apache.pekko.actor.typed.ActorSystem;

import java.util.concurrent.CompletionStage;

/**
 * What a database module provides so that the library can run on its own actor system:
 * {@code DurableAgents.on(storage)}. {@code Postgres.at(...)} in {@code durable-agents-postgres} is one.
 *
 * <p>Applications that create the actor system themselves do not need this; they use
 * {@code DurableAgents.builder(system)} and configure the journal as before.
 */
public interface Storage {

    /**
     * The settings that point the journal, snapshots, durable state and journal queries at this database.
     * They win over the application's own settings, because the runtime cannot work without them.
     */
    Config settings();

    /** Where payload text is kept. */
    PayloadStore payloadStore(ActorSystem<?> system);

    /** Creates the tables that do not exist yet. Completes at once if the storage is set not to create them. */
    CompletionStage<Void> createTables(ActorSystem<?> system);

    /** The guard that lets one instance at a time run on this database. */
    InstanceGuard guard(ActorSystem<?> system);

    /**
     * The table of nodes that lets several instances form a cluster. A storage that cannot do this refuses, and
     * the runtime then cannot be started with clustering on.
     */
    default ClusterNodes clusterNodes(ActorSystem<?> system) {
        throw new UnsupportedOperationException(describe() + " cannot run several instances as a cluster");
    }

    /** The database in words, for log lines and error messages. It must not contain the password. */
    String describe();
}
