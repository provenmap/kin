package com.provenmap.durableagents.governance;

/** The principal may not do this, or the action is missing something it needs, such as a reason. */
public final class NotAllowedException extends RuntimeException {

    public final boolean forbidden;

    public NotAllowedException(String message, boolean forbidden) {
        super(message);
        this.forbidden = forbidden;
    }
}
