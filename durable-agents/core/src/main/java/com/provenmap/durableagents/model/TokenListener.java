package com.provenmap.durableagents.model;

/** Receives model output tokens as they arrive. Called from the gateway's threads. */
@FunctionalInterface
public interface TokenListener {
    TokenListener NONE = token -> {};

    void onToken(String token);
}
