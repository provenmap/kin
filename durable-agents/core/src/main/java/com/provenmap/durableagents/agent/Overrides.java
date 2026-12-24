package com.provenmap.durableagents.agent;

import com.provenmap.durableagents.internal.JsonSerializable;

/**
 * Runs an agent with a named model, prompt version or agent version in place of the published one.
 * This is the eval hook: the application starts a run with overrides and reads its outcome.
 * Null fields keep the published choice.
 */
public record Overrides(String model, String promptVersion, String agentVersion) implements JsonSerializable {
    public static final Overrides NONE = new Overrides(null, null, null);

    public static Overrides model(String model) {
        return new Overrides(model, null, null);
    }

    public Overrides withPromptVersion(String v) {
        return new Overrides(model, v, agentVersion);
    }

    public Overrides withAgentVersion(String v) {
        return new Overrides(model, promptVersion, v);
    }

    public boolean isEmpty() {
        return model == null && promptVersion == null && agentVersion == null;
    }
}
