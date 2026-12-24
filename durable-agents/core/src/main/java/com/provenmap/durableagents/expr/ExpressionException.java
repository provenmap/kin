package com.provenmap.durableagents.expr;

/** An expression that does not parse or fails to evaluate. */
public final class ExpressionException extends RuntimeException {
    public ExpressionException(String message, Throwable cause) {
        super(message, cause);
    }
}
