package com.provenmap.durableagents.internal;

import com.provenmap.durableagents.storage.Storage;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import java.util.Map;

/** The settings of the actor system the library creates for {@code DurableAgents.on(storage)}. */
public final class SimpleStart {

    private SimpleStart() {}

    /**
     * From strongest to weakest: the storage's settings and the cluster provider, the builder's settings, system
     * properties, the application's {@code application.conf}, the library's defaults for a simple start
     * ({@code durable-agents-simple-start.conf}), and every library's {@code reference.conf}.
     */
    public static Config config(Storage storage, Map<String, Object> builderSettings) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) loader = SimpleStart.class.getClassLoader();
        Config forced = ConfigFactory.parseString("pekko.actor.provider = cluster").withFallback(storage.settings());
        Config simple = ConfigFactory.parseResources(SimpleStart.class.getClassLoader(), "durable-agents-simple-start.conf");
        Config config = forced
                .withFallback(ConfigFactory.parseMap(builderSettings, "DurableAgents.on(...).setting(...)"))
                .withFallback(ConfigFactory.defaultOverrides(loader))
                .withFallback(ConfigFactory.defaultApplication(loader))
                .withFallback(simple)
                .withFallback(ConfigFactory.defaultReferenceUnresolved(loader))
                .resolve();
        // The shutdown phase in which running tool calls finish must last longer than the wait for them.
        String phase = "pekko.coordinated-shutdown.phases.service-requests-done.timeout";
        java.time.Duration wait = config.getDuration("durable-agents.shutdown-wait");
        java.time.Duration phaseTimeout = config.getDuration(config.hasPath(phase) ? phase
                : "pekko.coordinated-shutdown.default-phase-timeout");
        if (phaseTimeout.compareTo(wait.plusSeconds(2)) < 0) {
            config = config.withValue(phase, com.typesafe.config.ConfigValueFactory.fromAnyRef(wait.plusSeconds(5).toMillis() + " ms"));
        }
        return config;
    }
}
