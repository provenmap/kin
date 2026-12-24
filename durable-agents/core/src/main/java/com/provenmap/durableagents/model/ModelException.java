package com.provenmap.durableagents.model;

/** A failed model call. {@link Kind#TRANSIENT} failures are retried by the agent's retry policy. */
public final class ModelException extends RuntimeException {

    public enum Kind { TRANSIENT, INVALID_REQUEST, AUTHENTICATION, UNKNOWN_MODEL }

    private final Kind kind;

    public ModelException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public ModelException(Kind kind, String message) {
        this(kind, message, null);
    }

    public Kind kind() {
        return kind;
    }

    public boolean retryable() {
        return kind == Kind.TRANSIENT;
    }
}
