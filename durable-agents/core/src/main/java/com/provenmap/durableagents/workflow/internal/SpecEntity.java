package com.provenmap.durableagents.workflow.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The published versions of one workflow's graph spec. Versions are numbered from 1 and never change once
 * published, so running instances can stay on the version they started with.
 */
public final class SpecEntity extends EventSourcedBehavior<SpecEntity.Command, SpecEntity.Event, SpecEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-spec");

    public sealed interface Command extends JsonSerializable {}

    /** Publishes a spec that has already been validated. */
    public record Publish(JsonNode spec, String by, ActorRef<Published> replyTo) implements Command {}

    /** @param version a version, or null for the newest */
    public record Get(Integer version, ActorRef<SpecReply> replyTo) implements Command {}

    public record Published(int version) implements JsonSerializable {}

    /** {@code spec} is null when there is no such version. */
    public record SpecReply(int version, JsonNode spec, int latest) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record SpecPublished(int version, JsonNode spec, String by, Instant at) implements Event {}

    public record State(List<JsonNode> versions) implements JsonSerializable {}

    public static Behavior<Command> create(String workflowId) {
        return new SpecEntity(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + workflowId));
    }

    private SpecEntity(PersistenceId id) {
        super(id);
    }

    @Override
    public State emptyState() {
        return new State(List.of());
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Publish.class, (s, c) -> {
                    int v = s.versions().size() + 1;
                    JsonNode withVersion = ((com.fasterxml.jackson.databind.node.ObjectNode) c.spec().deepCopy()).put("version", v);
                    return Effect().persist(new SpecPublished(v, withVersion, c.by(), Instant.now()))
                            .thenRun(ns -> c.replyTo().tell(new Published(v)));
                })
                .onCommand(Get.class, (s, c) -> {
                    int latest = s.versions().size();
                    int v = c.version() == null ? latest : c.version();
                    JsonNode spec = v >= 1 && v <= latest ? s.versions().get(v - 1) : null;
                    c.replyTo().tell(new SpecReply(v, spec, latest));
                    return Effect().none();
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(SpecPublished.class, (s, e) -> {
                    List<JsonNode> l = new ArrayList<>(s.versions());
                    l.add(e.spec());
                    return new State(l);
                })
                .build();
    }
}
