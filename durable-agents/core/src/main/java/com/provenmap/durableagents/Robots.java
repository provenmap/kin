package com.provenmap.durableagents;

import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.robot.RobotView;
import com.provenmap.durableagents.robot.internal.RobotEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** The robots of the fleets registered on this node. */
public final class Robots {

    private final Services svc;

    Robots(Services svc) {
        this.svc = svc;
    }

    public Set<String> ids() {
        return svc.robotIds();
    }

    public CompletionStage<RobotView> view(String robotId) {
        return svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robotId).ask(RobotEntity.Get::new, svc.askTimeout);
    }

    public CompletionStage<List<RobotView>> all() {
        List<CompletableFuture<RobotView>> asks = new ArrayList<>();
        for (String id : ids()) asks.add(view(id).toCompletableFuture());
        return CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).thenApply(v -> {
            List<RobotView> out = new ArrayList<>();
            for (CompletableFuture<RobotView> f : asks) out.add(f.join());
            return out;
        });
    }

    /** Throws inside the robot's entity, to show that it recovers. Needs durable-agents.allow-simulated-crash. */
    public void simulateCrash(String robotId) {
        svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robotId).tell(new RobotEntity.SimulateCrash());
    }
}
