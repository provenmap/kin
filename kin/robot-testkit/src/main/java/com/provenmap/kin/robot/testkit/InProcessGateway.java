package com.provenmap.kin.robot.testkit;

import com.provenmap.kin.robot.gateway.RobotGateway;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Serves a {@link RobotGateway} inside the test's JVM, with no port. Robots connect through {@link #channel()}. */
public final class InProcessGateway implements AutoCloseable {

    private final Server server;
    private final ManagedChannel channel;

    private InProcessGateway(Server server, ManagedChannel channel) {
        this.server = server;
        this.channel = channel;
    }

    public static InProcessGateway serve(RobotGateway gateway) {
        String name = InProcessServerBuilder.generateName();
        try {
            Server server = InProcessServerBuilder.forName(name).addService(gateway.service()).build().start();
            return new InProcessGateway(server, InProcessChannelBuilder.forName(name).build());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The channel every {@link TestRobot} of the test connects through. */
    public ManagedChannel channel() {
        return channel;
    }

    @Override
    public void close() {
        channel.shutdownNow();
        server.shutdownNow();
    }
}
