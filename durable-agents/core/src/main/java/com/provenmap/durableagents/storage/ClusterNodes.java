package com.provenmap.durableagents.storage;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * How the instances of a simple start find each other when clustering is on: each one keeps a row with its address
 * and a heartbeat in the database, so nothing but the database is needed to form the cluster.
 */
public interface ClusterNodes {

    /**
     * Records this node and starts its heartbeat. Nodes that start together take turns, so they all see the same
     * order.
     *
     * @param address this node's cluster address, such as {@code pekko://durable-agents@10.0.0.11:7355}
     * @param wait    how long to wait for an instance that runs without clustering to stop
     * @return the addresses of the live nodes, oldest first, this one included. The first is the one that forms
     *         the cluster if there is none yet.
     * @throws AnotherInstanceRunningException if an instance without clustering still runs after {@code wait}
     */
    List<String> register(String address, Duration wait);

    /** The addresses of the live nodes now, oldest first. */
    List<String> live();

    /** Called once, with the reason, if this node's heartbeat has failed for so long that others count it as gone. */
    void onLost(Consumer<String> listener);

    /** Removes this node's row. Safe to call more than once. */
    void leave();
}
