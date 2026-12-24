package com.provenmap.durableagents.tool;

/**
 * A failed tool call.
 * <ul>
 *   <li>{@link Kind#REJECTED}: the domain refused the call (a business rule). The message goes back to the
 *       model as the tool's result, so the agent can react.</li>
 *   <li>{@link Kind#TRANSIENT}: a failure worth retrying. Retried by policy, then reported as a typed failure.</li>
 *   <li>{@link Kind#FATAL}: not worth retrying. Reported as a typed failure at once.</li>
 * </ul>
 */
public final class ToolException extends RuntimeException {

    public enum Kind { REJECTED, TRANSIENT, FATAL }

    private final Kind kind;

    public ToolException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public ToolException(Kind kind, String message) {
        this(kind, message, null);
    }

    public static ToolException rejected(String message) {
        return new ToolException(Kind.REJECTED, message);
    }

    public static ToolException transientFailure(String message) {
        return new ToolException(Kind.TRANSIENT, message);
    }

    public Kind kind() {
        return kind;
    }
}
