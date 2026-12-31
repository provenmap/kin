package com.provenmap.kin.robot.testkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.RobotView;
import com.provenmap.kin.robot.gateway.GatewayFleets;
import com.provenmap.kin.robot.gateway.RobotAuthenticator;
import com.provenmap.kin.robot.gateway.RobotGateway;
import com.provenmap.kin.workflow.PublishResult;
import com.provenmap.kin.workflow.StartOptions;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A Kin runtime for work on a robot or a client library: one node, the journal in memory, a {@link RobotGateway} on
 * a plain-text port, and one fleet named {@code amr} with JSON state. Nothing is kept after it stops. Not for
 * production: there is no TLS, and without {@code --token} any robot may connect.
 *
 * <p>Options: {@code --port N} (default 7443; 0 picks a free port), {@code --token T} (every robot must send this
 * token), {@code --heartbeat-ms N} (default 1000), {@code --step-timeout D} (ISO-8601, default PT5M).
 *
 * <p>It prints {@code ready <port>} and then reads one command a line from standard input:
 *
 * <pre>
 * task &lt;capability&gt; [input JSON]   starts a workflow with one task node for a robot with that capability;
 *                                 prints "started &lt;instance&gt;", later "finished &lt;instance&gt; &lt;STATUS&gt; &lt;result JSON&gt;"
 * pause &lt;robot&gt; | resume &lt;robot&gt; | retire &lt;robot&gt;
 * robots                          prints one "robot &lt;id&gt; online=.. paused=.. task=.." line each, then "end"
 * quit
 * </pre>
 *
 * The task node waits for a free robot ({@code waitForFree}) and retries up to three times, so a {@code FAULT} gives
 * the task to another robot.
 */
public final class RobotDevServer implements AutoCloseable {

    private final ActorSystem<Void> system;
    private final Kin kin;
    private final RobotGateway gateway;
    private final Server server;
    private final String stepTimeout;
    private final Set<String> published = ConcurrentHashMap.newKeySet();
    private final AtomicLong seq = new AtomicLong();

    private RobotDevServer(int port, String token, Duration heartbeat, String stepTimeout) throws IOException {
        this.stepTimeout = stepTimeout;
        system = ActorSystem.create(Behaviors.empty(), "kin-robot-dev", config());
        Cluster cluster = Cluster.get(system);
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (cluster.selfMember().status() != MemberStatus.up()) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("The node did not come up");
            sleep(50);
        }
        gateway = RobotGateway.create(token == null ? RobotAuthenticator.insecureAllowAll()
                        : (robotId, fleet, t) -> token.equals(t))
                .heartbeatInterval(heartbeat).ackTimeout(Duration.ofSeconds(2));
        RobotType<JsonNode, JsonNode> amr = GatewayFleets.json("amr");
        kin = Kin.builder(system)
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(amr, gateway.connector(amr))
                .start();
        gateway.attach(kin);
        server = Grpc.newServerBuilderForPort(port, InsecureServerCredentials.create())
                .addService(gateway.service()).build().start();
    }

    /** Starts a server. {@code token} null lets any robot connect. */
    public static RobotDevServer start(int port, String token, Duration heartbeat) throws IOException {
        return new RobotDevServer(port, token, heartbeat, "PT5M");
    }

    private static Config config() {
        return ConfigFactory.parseString("""
                pekko.actor.provider = cluster
                pekko.remote.artery.canonical.hostname = 127.0.0.1
                pekko.remote.artery.canonical.port = 0
                pekko.cluster.sharding.distributed-data.durable.keys = []
                pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
                pekko.loggers = ["org.apache.pekko.event.slf4j.Slf4jLogger"]
                pekko.logging-filter = "org.apache.pekko.event.slf4j.Slf4jLoggingFilter"
                pekko.loglevel = WARNING
                pekko.coordinated-shutdown.exit-jvm = off
                kin.query-plugin-id = "pekko.persistence.testkit.query"
                kin.robot-offline-queue-limit = 60s
                kin.robot-send-retry-interval = 500ms
                kin.task-wait-interval = 500ms
                """)
                .withFallback(PersistenceTestKitPlugin.getInstance().config())
                .withFallback(PersistenceTestKitSnapshotPlugin.config())
                .withFallback(ConfigFactory.load());
    }

    public int port() {
        return server.getPort();
    }

    public Kin kin() {
        return kin;
    }

    public RobotGateway gateway() {
        return gateway;
    }

    /** Starts a workflow with one task node for a robot with this capability and returns the instance id. */
    public String startTask(String capability, JsonNode input) {
        String flow = "dev-" + capability;
        if (published.add(flow)) {
            PublishResult r = join(kin.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"%s","start":"work","nodes":[
                      {"id":"work","type":"task","timeout":"%s",
                       "assignTo":{"capability":"%s","kinds":["robot"],"waitForFree":true},
                       "input":"input","retry":{"maxAttempts":3,"backoff":"PT0.2S"},"next":"done"},
                      {"id":"done","type":"end","result":"state.work"}]}""".formatted(flow, stepTimeout, capability)), "dev"));
            if (!r.published()) throw new IllegalStateException("The workflow is not valid: " + r.validation());
        }
        String instance = flow + "-" + seq.incrementAndGet();
        join(kin.workflows().start(flow, instance, input == null ? Json.object() : input, StartOptions.defaults()));
        return instance;
    }

    private static <T> T join(java.util.concurrent.CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (Exception e) {
            throw new IllegalStateException(e.getCause() == null ? e : e.getCause());
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        gateway.close();
        server.shutdownNow();
        system.terminate();
    }

    private void run(BufferedReader in, PrintStream out) throws IOException {
        out.println("ready " + port());
        out.flush();
        String line;
        while ((line = in.readLine()) != null) {
            String[] parts = line.trim().split("\\s+", 3);
            try {
                switch (parts[0]) {
                    case "" -> { }
                    case "quit" -> {
                        return;
                    }
                    case "task" -> {
                        JsonNode input = parts.length > 2 ? Json.parse(parts[2]) : Json.object();
                        String instance = startTask(parts[1], input);
                        say(out, "started " + instance);
                        kin.workflows().awaitResult(instance, Duration.ofHours(1)).whenComplete((r, err) -> say(out,
                                err != null ? "finished " + instance + " ERROR " + Json.write(Json.text(String.valueOf(err.getMessage())))
                                        : "finished " + instance + " " + r.status() + " "
                                        + Json.write(r.result() != null ? r.result() : Json.text(String.valueOf(r.failure())))));
                    }
                    case "pause" -> {
                        join(kin.robots().pause(parts[1]));
                        say(out, "paused " + parts[1]);
                    }
                    case "resume" -> {
                        join(kin.robots().resume(parts[1]));
                        say(out, "resumed " + parts[1]);
                    }
                    case "retire" -> {
                        join(kin.robots().retire(parts[1]));
                        say(out, "retired " + parts[1]);
                    }
                    case "robots" -> {
                        for (RobotView v : join(kin.robots().all())) {
                            say(out, "robot " + v.id() + " online=" + v.online() + " paused=" + v.paused() + " task="
                                    + (v.taskId() == null ? "-" : v.taskId()));
                        }
                        say(out, "end");
                    }
                    default -> say(out, "error unknown command " + parts[0]);
                }
            } catch (RuntimeException e) {
                say(out, "error " + String.valueOf(e.getMessage()).replace('\n', ' '));
            }
        }
    }

    private static synchronized void say(PrintStream out, String line) {
        out.println(line);
        out.flush();
    }

    public static void main(String[] args) throws IOException {
        Map<String, String> opts = new java.util.HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) opts.put(args[i], args[i + 1]);
        try (RobotDevServer dev = new RobotDevServer(Integer.parseInt(opts.getOrDefault("--port", "7443")), opts.get("--token"),
                Duration.ofMillis(Long.parseLong(opts.getOrDefault("--heartbeat-ms", "1000"))),
                opts.getOrDefault("--step-timeout", "PT5M"))) {
            dev.run(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), System.out);
        }
        System.exit(0);
    }
}
