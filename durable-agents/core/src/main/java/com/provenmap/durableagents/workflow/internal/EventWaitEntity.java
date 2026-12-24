package com.provenmap.durableagents.workflow.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The workflow steps waiting for one domain event, keyed {@code <eventType>|<correlationKey>}.
 * A step waits for the next event published after it subscribed; events are not buffered.
 * Subscribing is idempotent, so a recovered workflow can subscribe again.
 */
public final class EventWaitEntity extends EventSourcedBehavior<EventWaitEntity.Command, EventWaitEntity.Event, EventWaitEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-eventwait");

    public record Waiter(String instanceId, String stepKey, int attempt) implements JsonSerializable {}

    public sealed interface Command extends JsonSerializable {}

    public record Subscribe(Waiter waiter) implements Command {}

    public record Publish(JsonNode payload, ActorRef<Delivered> replyTo) implements Command {}

    public record Delivered(int waiters) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record Subscribed(Waiter waiter) implements Event {}

    public record Released(List<Waiter> waiters) implements Event {}

    public record State(Set<Waiter> waiters) implements JsonSerializable {}

    public static Behavior<Command> create(String entityId) {
        return Behaviors.setup(ctx -> new EventWaitEntity(entityId, ClusterSharding.get(ctx.getSystem())));
    }

    private final ClusterSharding sharding;

    private EventWaitEntity(String entityId, ClusterSharding sharding) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + entityId));
        this.sharding = sharding;
    }

    @Override
    public State emptyState() {
        return new State(new LinkedHashSet<>());
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Subscribe.class, (s, c) -> s.waiters().contains(c.waiter()) ? Effect().none()
                        : Effect().persist(new Subscribed(c.waiter())))
                .onCommand(Publish.class, (s, c) -> {
                    List<Waiter> ws = List.copyOf(s.waiters());
                    if (ws.isEmpty()) {
                        if (c.replyTo() != null) c.replyTo().tell(new Delivered(0));
                        return Effect().none();
                    }
                    return Effect().persist(new Released(ws)).thenRun(ns -> {
                        for (Waiter w : ws) {
                            sharding.entityRefFor(WorkflowEntity.TYPE_KEY, w.instanceId())
                                    .tell(new WorkflowCommand.EventArrived(w.stepKey(), w.attempt(), c.payload()));
                        }
                        if (c.replyTo() != null) c.replyTo().tell(new Delivered(ws.size()));
                    });
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(Subscribed.class, (s, e) -> {
                    Set<Waiter> w = new LinkedHashSet<>(s.waiters());
                    w.add(e.waiter());
                    return new State(w);
                })
                .onEvent(Released.class, (s, e) -> {
                    Set<Waiter> w = new LinkedHashSet<>(s.waiters());
                    e.waiters().forEach(w::remove);
                    return new State(w);
                })
                .build();
    }
}
