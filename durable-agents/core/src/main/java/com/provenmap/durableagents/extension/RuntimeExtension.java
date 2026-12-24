package com.provenmap.durableagents.extension;

import com.provenmap.durableagents.DurableAgents;

/**
 * An add-on module, such as governance, registered with {@code DurableAgents.Builder.extension(...)}. The runtime
 * asks it for its {@link RuntimeOverrides} while it starts, lets it start its own sharded entities next to the
 * runtime's, and tells it when the runtime is up. Every node of a cluster must register the same extensions.
 */
public interface RuntimeExtension {

    /** What this extension changes while the application runs. Asked once, before anything starts. */
    default RuntimeOverrides overrides() {
        return RuntimeOverrides.NONE;
    }

    /** Starts the extension's own sharded entities. Called after the runtime's entities are initialised. */
    default void start(ExtensionContext context) {}

    /** The runtime is up; {@code runtime} can be used. */
    default void started(DurableAgents runtime) {}
}
