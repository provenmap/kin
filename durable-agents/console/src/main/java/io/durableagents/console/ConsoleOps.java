package io.durableagents.console;

import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.Route;

/** Workflows, participants, audit and erasure. */
final class ConsoleOps extends AllDirectives {

    private final ConsoleApi api;

    ConsoleOps(ConsoleApi api) {
        this.api = api;
    }

    Route routes(ConsoleApi.Caller c) {
        return reject();
    }
}
