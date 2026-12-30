package com.provenmap.durableagents.sample;

import com.provenmap.durableagents.postgres.DevPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Three copies of the sample, each from the packaged jar in its own process, on one Postgres with clustering on:
 * they form one cluster, carry on when one is killed in the middle of its work, and lose no answer in a rolling
 * deploy.
 */
class ClusterJarTest {

    static DevPostgres postgres;
    static final HttpClient http = HttpClient.newHttpClient();
    static final String ANSWER = "Order R-1042 (Desk lamp) is delivered.";

    /** One instance: its process, ports and log. */
    record Instance(Process process, int httpPort, int clusterPort, File log) {}

    @BeforeAll
    static void startDatabase() throws Exception {
        postgres = DevPostgres.startTemporary();
        // The application's own table, created once before the instances start, as a migration job does.
        // Three instances that start together must not each try to create it.
        try (var c = java.sql.DriverManager.getConnection("jdbc:postgresql://localhost:" + postgres.port() + "/postgres",
                "postgres", "postgres"); var s = c.createStatement()) {
            s.execute(Files.readString(java.nio.file.Path.of("src/main/resources/schema.sql")));
        }
    }

    @AfterAll
    static void stopDatabase() {
        if (postgres != null) postgres.close();
    }

    @Test
    void threeInstancesSurviveAKillAndARollingDeploy() throws Exception {
        List<Instance> all = new CopyOnWriteArrayList<>();
        List<Instance> retired = new CopyOnWriteArrayList<>();
        try {
            // Started together.
            List<CompletableFuture<Instance>> starting = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                int httpPort = PackagedJarTest.freePort();
                int clusterPort = PackagedJarTest.freePort();
                starting.add(CompletableFuture.supplyAsync(() -> start(httpPort, clusterPort)));
            }
            for (CompletableFuture<Instance> f : starting) all.add(f.get(120, TimeUnit.SECONDS));
            for (Instance i : all) waitForInstances(i, 3);

            // --- One is killed in the middle of its work. ---
            Instance victim = all.get(0);
            List<Instance> others = List.of(all.get(1), all.get(2));
            List<CompletableFuture<HttpResponse<String>>> asks = new ArrayList<>();
            for (int s = 0; s < 12; s++) {
                asks.add(askAsync(others.get(s % 2).httpPort(), "kill-" + s, "Where is order R-1042?"));
            }
            // Wait until the victim is in the middle of some lookups, then kill it: no shutdown, as after a crash.
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (lookups(victim) == 0 && System.nanoTime() < deadline) Thread.sleep(50);
            int running = lookups(victim);
            assertThat(running).as("sessions that were running on the killed instance").isPositive();
            victim.process().destroyForcibly().waitFor();
            all.remove(victim);

            // Every caller still gets its answer: the killed instance's sessions carry on on the other two.
            for (CompletableFuture<HttpResponse<String>> ask : asks) {
                HttpResponse<String> r = ask.get(120, TimeUnit.SECONDS);
                assertThat(r.statusCode()).isEqualTo(200);
                assertThat(r.body()).isEqualTo(ANSWER);
            }
            for (Instance i : others) waitForInstances(i, 2);

            // Back to three.
            all.add(start(PackagedJarTest.freePort(), PackagedJarTest.freePort()));
            for (Instance i : all) waitForInstances(i, 3);

            // --- A rolling deploy: each instance in turn is stopped and replaced, while customers keep asking. ---
            List<Instance> serving = new CopyOnWriteArrayList<>(all);
            AtomicBoolean deploying = new AtomicBoolean(true);
            AtomicInteger answered = new AtomicInteger();
            List<String> lost = new CopyOnWriteArrayList<>();
            List<Thread> customers = new ArrayList<>();
            for (int c = 0; c < 4; c++) {
                int customer = c;
                Thread t = new Thread(() -> {
                    int n = 0;
                    while (deploying.get()) {
                        String session = "deploy-" + customer + "-" + (n++ % 5);
                        try {
                            Instance target = serving.get((customer + n) % serving.size());
                            // A connection of its own for each request: a connection kept from an earlier request
                            // could belong to an instance that has since been replaced.
                            HttpResponse<String> r;
                            try (HttpClient fresh = HttpClient.newHttpClient()) {
                                r = fresh.sendAsync(request(target.httpPort(), session, "Where is order R-1042?"),
                                        HttpResponse.BodyHandlers.ofString()).get(120, TimeUnit.SECONDS);
                            }
                            if (r.statusCode() == 200 && r.body().equals(ANSWER)) answered.incrementAndGet();
                            else lost.add(session + ": " + r.statusCode() + " " + r.body());
                        } catch (java.util.concurrent.ExecutionException e) {
                            // The instance was taken out of service between choosing it and connecting, which a
                            // load balancer hides. A request that was accepted must be answered.
                            if (!(e.getCause() instanceof java.net.ConnectException)) lost.add(session + ": " + e.getCause());
                        } catch (Exception e) {
                            lost.add(session + ": " + e);
                        }
                    }
                }, "customer-" + c);
                t.start();
                customers.add(t);
            }
            for (Instance old : List.copyOf(all)) {
                serving.remove(old);                 // the load balancer stops sending it new requests
                Thread.sleep(300);
                PackagedJarTest.stop(old.process()); // SIGTERM: open requests finish, then it leaves the cluster
                all.remove(old);
                retired.add(old);
                Instance replacement = start(old.httpPort(), old.clusterPort());
                all.add(replacement);
                waitForInstances(replacement, 3);
                serving.add(replacement);
            }
            Thread.sleep(2000);
            deploying.set(false);
            for (Thread t : customers) t.join(130_000);

            assertThat(lost).as("requests that were accepted and not answered").isEmpty();
            assertThat(answered.get()).isGreaterThan(20);
        } catch (Throwable t) {
            for (Instance i : retired) System.out.println("---- log of the stopped instance on port " + i.httpPort() + "\n" + tail(i.log()));
            for (Instance i : all) System.out.println("---- log of instance on port " + i.httpPort() + "\n" + tail(i.log()));
            throw t;
        } finally {
            for (Instance i : all) i.process().destroyForcibly();
        }
    }

    static Instance start(int httpPort, int clusterPort) {
        try {
            File log = Files.createTempFile("support-sample-" + httpPort + "-", ".log").toFile();
            Process p = new ProcessBuilder(System.getProperty("sample.java"),
                    "-Dpekko.cluster.split-brain-resolver.stable-after=5s",
                    "-jar", System.getProperty("sample.jar"),
                    "--server.port=" + httpPort,
                    "--spring.datasource.url=jdbc:postgresql://localhost:" + postgres.port() + "/postgres",
                    "--durable-agents.cluster.enabled=true",
                    "--durable-agents.cluster.hostname=127.0.0.1",
                    "--durable-agents.cluster.port=" + clusterPort,
                    "--spring.sql.init.mode=never",
                    "--sample.lookup-delay=1500")
                    .redirectErrorStream(true).redirectOutput(log).start();
            Instance instance = new Instance(p, httpPort, clusterPort, log);
            long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
            while (System.nanoTime() < deadline) {
                if (!p.isAlive()) throw new AssertionError("The application stopped while starting:\n" + tail(log));
                try {
                    if (PackagedJarTest.health(httpPort).contains("\"status\":\"UP\"")) return instance;
                } catch (Exception notYet) {
                    // not listening yet
                }
                Thread.sleep(300);
            }
            p.destroyForcibly();
            throw new AssertionError("The application did not start in 120 seconds:\n" + tail(log));
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static void waitForInstances(Instance i, int expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        String health = "";
        while (System.nanoTime() < deadline) {
            health = PackagedJarTest.health(i.httpPort());
            if (health.contains("\"instances\":" + expected)) return;
            Thread.sleep(300);
        }
        throw new AssertionError("The instance on port " + i.httpPort() + " does not see " + expected + " instances: " + health);
    }

    static int lookups(Instance i) throws java.io.IOException {
        return (int) Files.readAllLines(i.log().toPath()).stream().filter(l -> l.contains("Looking up order")).count();
    }

    static String tail(File log) {
        try {
            List<String> lines = Files.readAllLines(log.toPath());
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 60), lines.size()));
        } catch (java.io.IOException e) {
            return "(no log: " + e + ")";
        }
    }

    static CompletableFuture<HttpResponse<String>> askAsync(int port, String session, String question) {
        return http.sendAsync(request(port, session, question), HttpResponse.BodyHandlers.ofString());
    }

    static HttpRequest request(int port, String session, String question) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/support/" + session))
                .timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(question)).build();
    }
}
