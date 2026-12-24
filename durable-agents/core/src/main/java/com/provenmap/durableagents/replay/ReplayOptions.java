package com.provenmap.durableagents.replay;

import com.provenmap.durableagents.model.ModelGateway;

/**
 * What to replay against.
 *
 * @param model         the model to ask instead of the recorded one; null keeps the recorded model
 * @param promptVersion the prompt version to use instead of the recorded one; null keeps it
 * @param turnId        replay only this turn; null replays every recorded turn
 * @param gateway       a gateway to use instead of the runtime's own, for example one serving a candidate model
 * @param runHooks      run the agent's current tool hooks again instead of using their recorded outcomes, to test a
 *                      new or changed hook against real past sessions
 */
public record ReplayOptions(String model, String promptVersion, String turnId, ModelGateway gateway, boolean runHooks) {

    public ReplayOptions(String model, String promptVersion, String turnId, ModelGateway gateway) {
        this(model, promptVersion, turnId, gateway, false);
    }

    public ReplayOptions runningHooks() {
        return new ReplayOptions(model, promptVersion, turnId, gateway, true);
    }

    public static ReplayOptions model(String model) {
        return new ReplayOptions(model, null, null, null);
    }

    public static ReplayOptions sameModel() {
        return new ReplayOptions(null, null, null, null);
    }

    public ReplayOptions withPromptVersion(String v) {
        return new ReplayOptions(model, v, turnId, gateway, runHooks);
    }

    public ReplayOptions onlyTurn(String id) {
        return new ReplayOptions(model, promptVersion, id, gateway, runHooks);
    }

    public ReplayOptions via(ModelGateway g) {
        return new ReplayOptions(model, promptVersion, turnId, g, runHooks);
    }
}
