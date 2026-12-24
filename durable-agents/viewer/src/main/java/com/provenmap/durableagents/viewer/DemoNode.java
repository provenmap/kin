package com.provenmap.durableagents.viewer;

import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.receptionist.Receptionist;
import org.apache.pekko.actor.typed.receptionist.ServiceKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * Demo mode only: lets the dev viewer stop a node so the audience can watch its sessions and workflow instances move
 * to another node. Install it on every node of a demo cluster, and never in production.
 * Stopping halts the JVM at once, without a graceful leave, as a crash would.
 */
public final class DemoNode {

    public static final ServiceKey<Command> KEY = ServiceKey.create(Command.class, "durable-agents-demo-node");

    public interface Command extends JsonSerializable {}

    public record Halt(String requestedBy) implements Command {}

    private static final Logger log = LoggerFactory.getLogger(DemoNode.class);

    private DemoNode() {}

    /** Starts the demo agent on this node if {@code enabled}; does nothing otherwise. */
    public static void install(ActorSystem<?> system, boolean enabled) {
        if (!enabled) return;
        ActorRef<Command> ref = system.systemActorOf(behavior(), "durable-agents-demo-node", Props.empty());
        system.receptionist().tell(Receptionist.register(KEY, ref));
    }

    private static Behavior<Command> behavior() {
        return Behaviors.receive(Command.class).onMessage(Halt.class, h -> {
            log.warn("Demo mode: halting this node now, as asked by {}", h.requestedBy());
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(Duration.ofMillis(200));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                Runtime.getRuntime().halt(137);
            }, "demo-halt");
            t.setDaemon(false);
            t.start();
            return Behaviors.same();
        }).build();
    }
}
