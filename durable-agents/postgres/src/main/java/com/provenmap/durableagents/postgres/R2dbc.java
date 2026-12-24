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
}
