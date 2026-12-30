package com.provenmap.durableagents.spring;

import com.provenmap.durableagents.DurableAgents;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * Up while the runtime runs, which means it holds its lease on the database or its place in the cluster. The
 * detail {@code instances} is the number of instances this one sees running, itself included. If the runtime stops itself, for
 * instance because it could not renew the lease, this goes down so that the platform restarts the application.
 */
public final class DurableAgentsHealthIndicator implements HealthIndicator {

    private final DurableAgents runtime;
    private final String storage;

    DurableAgentsHealthIndicator(DurableAgents runtime, String storage) {
        this.runtime = runtime;
        this.storage = storage;
    }

    @Override
    public Health health() {
        if (runtime.running()) {
            int members = 0;
            for (var m : org.apache.pekko.cluster.typed.Cluster.get(runtime.system()).state().getMembers()) {
                if (m.status() == org.apache.pekko.cluster.MemberStatus.up()) members++;
            }
            return Health.up().withDetail("storage", storage).withDetail("instances", members).build();
        }
        return runtime.stoppedBecause()
                .map(reason -> Health.down().withDetail("storage", storage).withDetail("reason", reason).build())
                .orElseGet(() -> Health.outOfService().withDetail("storage", storage).withDetail("reason", "Not started yet").build());
    }
}
