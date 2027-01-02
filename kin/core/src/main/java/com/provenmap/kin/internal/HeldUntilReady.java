package com.provenmap.kin.internal;

import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;

import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Starts an entity only once the settings it runs under have been loaded. Until then it keeps its messages and does
 * not recover, so an open turn or step is not carried on without them either.
 */
public final class HeldUntilReady {

    private static final int MAX_HELD = 1000;

    private enum Ready { READY }

    private HeldUntilReady() {}

    /** {@code behavior} at once when {@code ready} is complete, else as soon as it is. */
    @SuppressWarnings("unchecked")
    public static <T> Behavior<T> of(CompletionStage<Void> ready, Supplier<Behavior<T>> behavior) {
        if (ready.toCompletableFuture().isDone()) return behavior.get();
        // Object, so the actor can be told it is ready without adding a message to every entity's protocol.
        return Behaviors.<Object>setup(ctx -> {
            var self = ctx.getSelf();
            ready.whenComplete((v, err) -> self.tell(Ready.READY));
            return Behaviors.withStash(MAX_HELD, held -> Behaviors.receive(Object.class)
                    .onMessage(Ready.class, r -> held.unstashAll((Behavior<Object>) (Behavior<?>) behavior.get()))
                    .onAnyMessage(m -> {
                        // Past the limit a message is dropped as if it were lost on the way; senders ask again or time out.
                        if (!held.isFull()) held.stash(m);
                        return Behaviors.same();
                    })
                    .build());
        }).narrow();
    }
}
