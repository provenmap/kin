package com.provenmap.durableagents.storage;

/** Another instance holds the database's lease, and did not give it up in the time this one was set to wait. */
public final class AnotherInstanceRunningException extends IllegalStateException {

    private final String holder;

    public AnotherInstanceRunningException(String holder, String message) {
        super(message);
        this.holder = holder;
    }

    /** The instance that holds the lease: host, process id and when it started. */
    public String holder() {
        return holder;
    }
}
