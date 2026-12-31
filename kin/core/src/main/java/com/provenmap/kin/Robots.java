package com.provenmap.kin;

import com.provenmap.kin.internal.Services;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.participant.Registration;
import com.provenmap.kin.participant.internal.DirectoryEntity;
import com.provenmap.kin.robot.RobotInfo;
import com.provenmap.kin.robot.RobotView;
import com.provenmap.kin.robot.internal.RobotEntity;
import org.apache.pekko.Done;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The robots of the fleets registered on this node: those a connector listed at startup and those enrolled at run
 * time.
 */
public final class Robots {

    private final Services svc;

    Robots(Services svc) {
        this.svc = svc;
    }

    /** The robots the connectors on this node listed at startup. {@link #all()} also has those enrolled later. */
    public Set<String> ids() {
        return svc.robotIds();
    }

    public CompletionStage<RobotView> view(String robotId) {
        return svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robotId).ask(RobotEntity.Get::new, svc.askTimeout);
    }

    /** Every robot a connector listed at startup and every active robot in the directory, sorted by id. */
    public CompletionStage<List<RobotView>> all() {
        return svc.sharding().entityRefFor(DirectoryEntity.TYPE_KEY, ParticipantId.Kind.ROBOT.word())
                .<DirectoryEntity.Found>ask(r -> new DirectoryEntity.Find(null, r), svc.askTimeout)
                .thenCompose(found -> {
                    Set<String> ids = new TreeSet<>(ids());
                    for (Registration r : found.registrations()) ids.add(r.id().id());
                    List<CompletableFuture<RobotView>> asks = new ArrayList<>();
                    for (String id : ids) asks.add(view(id).toCompletableFuture());
                    return CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).thenApply(v -> {
                        List<RobotView> out = new ArrayList<>();
                        for (CompletableFuture<RobotView> f : asks) out.add(f.join());
                        return out;
                    });
                });
    }

    /**
     * Adds a robot while the runtime is up, or updates its capabilities and location. {@code type} is the name of a
     * {@code RobotType} registered with {@code fleet(...)} on every node; its connector must be able to reach the
     * robot. The type is journaled by the robot's entity, and the robot is registered in the directory so task
     * nodes can choose it. Enrolling a retired robot makes it active again.
     */
    public CompletionStage<Void> enrol(String type, RobotInfo robot) {
        if (svc.fleetOfType(type) == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("No fleet is registered for robot type '"
                    + type + "'. Register it with fleet(...) on the builder, on every node."));
        }
        return svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robot.id())
                .<Done>ask(r -> new RobotEntity.Enrol(type, r), svc.askTimeout)
                .thenCompose(done -> svc.sharding().entityRefFor(DirectoryEntity.TYPE_KEY, ParticipantId.Kind.ROBOT.word())
                        .<Done>ask(r -> new DirectoryEntity.Register(new Registration(ParticipantId.robot(robot.id()),
                                robot.capabilities(), robot.location(), true), r), svc.askTimeout))
                .thenApply(done -> null);
    }

    /**
     * Takes a robot out of service: it is never chosen again, and a task it holds fails with
     * {@code ROBOT_UNAVAILABLE}, which the step's {@code retry} gives to another robot. The robot is sent a cancel for that task.
     */
    public CompletionStage<Void> retire(String robotId) {
        return svc.sharding().entityRefFor(DirectoryEntity.TYPE_KEY, ParticipantId.Kind.ROBOT.word())
                .<Done>ask(r -> new DirectoryEntity.Retire(ParticipantId.robot(robotId), r), svc.askTimeout)
                .thenCompose(done -> svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robotId)
                        .<Done>ask(RobotEntity.Retire::new, svc.askTimeout))
                .thenApply(done -> null);
    }

    /**
     * Pauses a robot: it is not chosen for new tasks, and it is sent {@code PAUSE} so it holds the task it has. The
     * pause is journaled; a robot that is offline gets the command when it connects. The task stays with the robot
     * and its step keeps its {@code timeout}.
     */
    public CompletionStage<Void> pause(String robotId) {
        return svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robotId)
                .<Done>ask(r -> new RobotEntity.Pause(true, r), svc.askTimeout).thenApply(done -> null);
    }

    /** Ends a pause: the robot is sent {@code RESUME} and can be chosen again. */
    public CompletionStage<Void> resume(String robotId) {
        return svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robotId)
                .<Done>ask(r -> new RobotEntity.Pause(false, r), svc.askTimeout).thenApply(done -> null);
    }

    /** Throws inside the robot's entity, to show that it recovers. Needs kin.allow-simulated-crash. */
    public void simulateCrash(String robotId) {
        svc.sharding().entityRefFor(RobotEntity.TYPE_KEY, robotId).tell(new RobotEntity.SimulateCrash());
    }
}
