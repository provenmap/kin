package com.provenmap.durableagents.extension;

import com.provenmap.durableagents.activity.ActivityFeed;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.cluster.sharding.typed.ClusterShardingSettings;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;
import org.apache.pekko.cluster.sharding.typed.javadsl.Entity;

import java.time.Duration;

/**
 * What an extension gets while the runtime starts.
 *
 * @param remembered sharding settings for entities that must keep running, such as ones with timers
 * @param role       the cluster role the runtime's entities run on, or null for every node
 */
public record ExtensionContext(ActorSystem<?> system, ClusterSharding sharding, ActivityFeed activity,
                               Duration askTimeout, ClusterShardingSettings remembered, String role) {

    /** Starts a sharded entity on the same nodes as the runtime's own. */
    public <M, E> void init(Entity<M, E> entity) {
        sharding.init(role == null ? entity : entity.withRole(role));
    }
}
