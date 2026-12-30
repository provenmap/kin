package com.provenmap.durableagents.postgres;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Mono;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Runs work on a connection taken from the pool and returns it when done. */
final class R2dbc {

    private R2dbc() {}

    static <T> CompletableFuture<T> withConnection(ConnectionFactory factory, Function<Connection, Mono<T>> work) {
        return Mono.usingWhen(Mono.from(factory.create()), work, c -> Mono.from(c.close()),
                        (c, err) -> Mono.from(c.close()), c -> Mono.from(c.close()))
                .toFuture();
    }

    /**
     * Runs work in a transaction that holds the library's advisory lock, so that instances which start together
     * take turns. The lock is given back when the transaction ends.
     */
    static <T> CompletableFuture<T> locked(ConnectionFactory factory, Function<Connection, Mono<T>> work) {
        return withConnection(factory, c -> Mono.from(c.beginTransaction())
                .then(reactor.core.publisher.Flux.from(c.createStatement("SELECT pg_advisory_xact_lock(" + DurableAgentsSchema.LOCK_KEY + ")").execute())
                        .flatMap(r -> r.map((row, meta) -> 1)).then())
                .then(Mono.defer(() -> work.apply(c)))
                .flatMap(v -> Mono.from(c.commitTransaction()).thenReturn(v))
                .onErrorResume(e -> Mono.from(c.rollbackTransaction()).onErrorResume(x -> Mono.empty()).then(Mono.error(e))));
    }
}
