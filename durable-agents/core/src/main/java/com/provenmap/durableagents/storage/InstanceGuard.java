package com.provenmap.durableagents.storage;

import java.time.Duration;
import java.util.function.Consumer;

/**
 * Lets one instance at a time run on a database. An instance holds a lease that it renews while it runs; another
 * instance can take the lease only after it was released or has run out.
 *
 * <p>The guard cannot stop a process that was frozen for longer than the lease from waking up while another
 * instance runs. The journal refuses that process's writes, but a call to an outside system that it had already
 * begun can still complete. Tools that change something should use the idempotency key.
 */
public interface InstanceGuard {

    /**
     * Takes the lease, waiting up to {@code wait} for another instance to release it or for its lease to run out.
     *
     * @throws AnotherInstanceRunningException if another instance still holds the lease after {@code wait}
     */
    void acquire(Duration wait);

    /**
     * Called once, with the reason, if this instance can no longer be sure it holds the lease. The runtime stops
     * itself when that happens. Set before {@link #acquire}.
     */
    void onLost(Consumer<String> listener);

    /** True while this instance holds the lease. */
    boolean held();

    /** Gives the lease up at once, so the next instance does not wait. Safe to call more than once. */
    void release();
}
