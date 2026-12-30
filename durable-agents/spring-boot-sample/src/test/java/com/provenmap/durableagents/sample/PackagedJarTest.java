package com.provenmap.durableagents.sample;

import com.provenmap.durableagents.postgres.DevPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Starts the sample from its packaged jar, as a deployment does, and talks to it over HTTP. */
class PackagedJarTest {

    static DevPostgres postgres;
    static final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startDatabase() {
        postgres = DevPostgres.startTemporary();
    }

    @AfterAll
    static void stopDatabase() {
        if (postgres != null) postgres.close();
    }

    @Test
    void runsFromItsJarAndRemembersAfterARestart() throws Exception {
        int port = freePort();
        Process first = start(port);
        try {
            assertThat(health(port)).contains("\"status\":\"UP\"").contains("durableAgents");
            assertThat(ask(port, "customer-7", "Where is order R-1042?")).isEqualTo("Order R-1042 (Desk lamp) is delivered.");
            assertThat(ask(port, "customer-7", "Please refund R-1042")).isEqualTo("Order R-1042 is refunded.");
        } finally {
            stop(first);
        }
        // A normal stop: the application exits by itself, and promptly.
        assertThat(first.exitValue()).isIn(0, 143);

        Process second = start(port);
        try {
            assertThat(ask(port, "customer-7", "Which order did I ask about?")).isEqualTo("You asked about order R-1042.");
        } finally {
            stop(second);
        }
    }

    static Process start(int port) throws Exception {
        File log = Files.createTempFile("support-sample", ".log").toFile();
        Process p = new ProcessBuilder(System.getProperty("sample.java"), "-jar", System.getProperty("sample.jar"),
                "--server.port=" + port,
                "--spring.datasource.url=jdbc:postgresql://localhost:" + postgres.port() + "/postgres")
                .redirectErrorStream(true).redirectOutput(log).start();
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            if (!p.isAlive()) throw new AssertionError("The application stopped while starting:\n" + Files.readString(log.toPath()));
            try {
                if (health(port).contains("\"status\":\"UP\"")) return p;
            } catch (Exception notYet) {
                Thread.sleep(300);
            }
        }
        p.destroyForcibly();
        throw new AssertionError("The application did not start in 90 seconds:\n" + Files.readString(log.toPath()));
    }

    static void stop(Process p) throws InterruptedException {
        p.destroy(); // SIGTERM, as a platform sends
        if (!p.waitFor(40, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("The application did not stop within 40 seconds of being asked to");
        }
    }

    static String health(int port) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    static String ask(int port, String session, String question) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/support/" + session))
                .POST(HttpRequest.BodyPublishers.ofString(question)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        return r.body();
    }

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
