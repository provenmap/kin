package com.provenmap.durableagents.agent.internal;

import com.provenmap.durableagents.activity.ActivityFeed;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.json.Json;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.RecoveryCompleted;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.SignalHandler;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Operator controls for one agent type: pause, resume and the active (published) version.
 * Status changes are pushed to every node's {@link AgentControlCache}; sessions paused because their
 * type was paused register here and are woken on resume.
 */
public final class AgentControlEntity
        extends EventSourcedBehavior<AgentControlEntity.Command, AgentControlEntity.Event, AgentControlEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-control");

    public sealed interface Command extends JsonSerializable {}

    public record Pause(String by, String reason, ActorRef<Status> replyTo) implements Command {}

    public record Resume(String by, ActorRef<Status> replyTo) implements Command {}

    public record SetActiveVersion(String version, String by, ActorRef<Status> replyTo) implements Command {}

    public record GetStatus(ActorRef<Status> replyTo) implements Command {}

    public record RegisterWaiting(String sessionEntityId) implements Command {}

    public record Status(String agentType, boolean paused, String activeVersion) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record Paused(String by, String reason) implements Event {}

    public record Resumed(String by) implements Event {}

    public record ActiveVersionSet(String version, String by) implements Event {}

    public record WaitingRegistered(String sessionEntityId) implements Event {}

    public record State(boolean paused, String activeVersion, Set<String> waiting) implements JsonSerializable {}

    private final String agentType;
    private final ActorContext<Command> ctx;
    private final Consumer<Status> publish;
    private final ClusterSharding sharding;
    private final ActivityFeed activity;

    public static Behavior<Command> create(String agentType, Consumer<Status> publish, ActivityFeed activity) {
        return Behaviors.setup(ctx -> new AgentControlEntity(ctx, agentType, publish, activity));
    }

    private AgentControlEntity(ActorContext<Command> ctx, String agentType, Consumer<Status> publish,
                               ActivityFeed activity) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + agentType));
        this.ctx = ctx;
        this.agentType = agentType;
        this.publish = publish;
        this.sharding = ClusterSharding.get(ctx.getSystem());
        this.activity = activity;
    }

    @Override
    public State emptyState() {
        return new State(false, null, new LinkedHashSet<>());
    }

    private Status status(State s) {
        return new Status(agentType, s.paused(), s.activeVersion());
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Pause.class, (s, c) -> Effect().persist(new Paused(c.by(), c.reason())).thenRun(ns -> {
                    publish.accept(status(ns));
                    activity.publish("agent", agentType, "AgentPaused", Json.object().put("by", c.by()).put("reason", c.reason()));
                    c.replyTo().tell(status(ns));
                }))
                .onCommand(Resume.class, (s, c) -> Effect().persist(new Resumed(c.by())).thenRun(ns -> {
                    publish.accept(status(ns));
                    activity.publish("agent", agentType, "AgentResumed", Json.object().put("by", c.by()));
                    for (String sessionId : s.waiting()) {
                        sharding.entityRefFor(AgentSessionEntity.TYPE_KEY, sessionId).tell(new SessionCommand.Wake());
                    }
                    c.replyTo().tell(status(ns));
                }))
                .onCommand(SetActiveVersion.class, (s, c) -> Effect().persist(new ActiveVersionSet(c.version(), c.by()))
                        .thenRun(ns -> {
                            publish.accept(status(ns));
                            activity.publish("agent", agentType, "AgentVersionSet",
                                    Json.object().put("version", c.version()).put("by", c.by()));
                            c.replyTo().tell(status(ns));
                        }))
                .onCommand(GetStatus.class, (s, c) -> {
                    c.replyTo().tell(status(s));
                    return Effect().none();
                })
                .onCommand(RegisterWaiting.class, (s, c) -> {
                    if (!s.paused()) {
                        sharding.entityRefFor(AgentSessionEntity.TYPE_KEY, c.sessionEntityId()).tell(new SessionCommand.Wake());
                        return Effect().none();
                    }
                    return s.waiting().contains(c.sessionEntityId()) ? Effect().none()
                            : Effect().persist(new WaitingRegistered(c.sessionEntityId()));
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(Paused.class, (s, e) -> new State(true, s.activeVersion(), s.waiting()))
                .onEvent(Resumed.class, (s, e) -> new State(false, s.activeVersion(), new LinkedHashSet<>()))
                .onEvent(ActiveVersionSet.class, (s, e) -> new State(s.paused(), e.version(), s.waiting()))
                .onEvent(WaitingRegistered.class, (s, e) -> {
                    Set<String> w = new LinkedHashSet<>(s.waiting());
                    w.add(e.sessionEntityId());
                    return new State(s.paused(), s.activeVersion(), w);
                })
                .build();
    }

    @Override
    public SignalHandler<State> signalHandler() {
        return newSignalHandlerBuilder()
                .onSignal(RecoveryCompleted.instance(), s -> publish.accept(status(s)))
                .build();
    }

    /** Lists waiting sessions; used in tests. */
    static List<String> waiting(State s) {
        return new ArrayList<>(s.waiting());
    }
}
