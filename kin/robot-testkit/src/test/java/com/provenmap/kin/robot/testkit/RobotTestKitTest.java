package com.provenmap.kin.robot.testkit;

import com.provenmap.kin.json.Json;
import com.provenmap.kin.robot.RobotView;
import com.provenmap.kin.robot.gateway.v1.Command;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Robot infrastructure phases 2 and 3 over the wire: the reconnect merge, pause and resume, milestones, and waiting
 * for a free robot, with the test kit's robot against the development server on a real port.
 */
class RobotTestKitTest {

    static final Duration MAX = Duration.ofSeconds(10);
    static RobotDevServer dev;
    static ManagedChannel channel;

    @BeforeAll
    static void start() throws Exception {
        dev = RobotDevServer.start(0, "dev-token", Duration.ofMillis(200));
        channel = Grpc.newChannelBuilder("127.0.0.1:" + dev.port(), InsecureChannelCredentials.create()).build();
    }

    @AfterAll
    static void stop() {
        channel.shutdownNow();
        dev.close();
    }

    static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void waitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + MAX.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Condition not met within " + MAX);
    }

    static TestRobot.Setup robot(String id) {
        return TestRobot.named(id).fleet("amr").token("dev-token");
    }

    @Test
    void aHandlerRobotTakesATaskAndItsMilestonesReachTheResult() {
        AtomicInteger runs = new AtomicInteger();
        try (TestRobot r = robot("K1").handle("tk-scan", input -> {
            runs.incrementAndGet();
            return Json.object().put("rack", input.path("rack").asText()).put("temperature", 41);
        }).connect(channel).awaitWelcome(MAX)) {
            String instance = dev.startTask("tk-scan", Json.object().put("rack", "R-7"));
            WorkflowResult result = await(dev.kin().workflows().awaitResult(instance, MAX));
            assertThat(result.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
            assertThat(result.result().path("by").asText()).isEqualTo("robot:K1");
            assertThat(result.result().path("data").path("rack").asText()).isEqualTo("R-7");
            assertThat(runs).hasValue(1);
        }

        try (TestRobot r = robot("K2").capabilities("tk-stages").connect(channel).awaitWelcome(MAX)) {
            String instance = dev.startTask("tk-stages", Json.object());
            String taskId = r.awaitCommand(Command.Kind.ASSIGN, MAX).getTaskId();
            r.awaitAcknowledged(r.milestone(taskId, Json.object().put("stage", "at-rack")), MAX);
            r.awaitAcknowledged(r.progress(taskId, Json.object().put("percent", 60)), MAX);
            r.awaitAcknowledged(r.done(taskId, Json.object().put("ok", true)), MAX);
            WorkflowResult result = await(dev.kin().workflows().awaitResult(instance, MAX));
            assertThat(result.result().path("milestones")).hasSize(1);
            assertThat(result.result().path("milestones").get(0).path("detail").path("stage").asText()).isEqualTo("at-rack");
        }
    }

    @Test
    void aRobotThatComesBackWithoutItsTaskGetsItAgainAndTheTaskIsDoneOnce() {
        String instance;
        String taskId;
        String key;
        try (TestRobot first = robot("K3").capabilities("tk-merge").connect(channel).awaitWelcome(MAX)) {
            instance = dev.startTask("tk-merge", Json.object());
            Command assign = first.awaitCommand(Command.Kind.ASSIGN, MAX);
            taskId = assign.getTaskId();
            key = assign.getIdempotencyKey();
            waitUntil(() -> "SENT".equals(await(dev.kin().robots().view("K3")).taskStatus()));
            first.dropLink();
        }
        waitUntil(() -> !await(dev.kin().robots().view("K3")).online());

        // The robot process started again with nothing on disk: it holds no task.
        try (TestRobot second = robot("K3").capabilities("tk-merge").connect(channel).awaitWelcome(MAX)) {
            Command again = second.awaitCommand(Command.Kind.ASSIGN, MAX);
            assertThat(again.getTaskId()).isEqualTo(taskId);
            assertThat(again.getIdempotencyKey()).isEqualTo(key);
            second.awaitAcknowledged(second.done(taskId, Json.object().put("ok", true)), MAX);
            assertThat(await(dev.kin().workflows().awaitResult(instance, MAX)).status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        }

        // It comes back once more still listing the finished task: the server tells it to forget the task.
        try (TestRobot third = robot("K3").capabilities("tk-merge").holding(taskId).connect(channel).awaitWelcome(MAX)) {
            assertThat(third.awaitCommand(Command.Kind.CANCEL, MAX).getTaskId()).isEqualTo(taskId);
            assertThat(third.commands(Command.Kind.ASSIGN)).isEmpty();
        }
    }

    @Test
    void aResultThatFinishedWhileTheLinkWasDownIsDeliveredAfterReconnect() {
        String instance;
        String taskId;
        try (TestRobot first = robot("K4").capabilities("tk-late").connect(channel).awaitWelcome(MAX)) {
            instance = dev.startTask("tk-late", Json.object());
            taskId = first.awaitCommand(Command.Kind.ASSIGN, MAX).getTaskId();
            waitUntil(() -> "SENT".equals(await(dev.kin().robots().view("K4")).taskStatus()));
            first.dropLink();
        }
        waitUntil(() -> !await(dev.kin().robots().view("K4")).online());
        assertThat(await(dev.kin().workflows().status(instance)).status()).isEqualTo(WorkflowStatus.Status.RUNNING);

        try (TestRobot back = robot("K4").capabilities("tk-late").holding(taskId).connect(channel).awaitWelcome(MAX)) {
            back.awaitAcknowledged(back.done(taskId, Json.object().put("late", true)), MAX);
            WorkflowResult result = await(dev.kin().workflows().awaitResult(instance, MAX));
            assertThat(result.result().path("data").path("late").asBoolean()).isTrue();
            assertThat(back.commands(Command.Kind.ASSIGN)).isEmpty();
        }
    }

    @Test
    void pauseAndResumeReachTheRobotAndAWaitingTaskIsGivenAfterResume() {
        try (TestRobot r = robot("K5").capabilities("tk-pause").connect(channel).awaitWelcome(MAX)) {
            waitUntil(() -> await(dev.kin().robots().view("K5")).online());
            await(dev.kin().robots().pause("K5"));
            r.awaitCommand(Command.Kind.PAUSE, MAX);
            waitUntil(r::paused);

            String instance = dev.startTask("tk-pause", Json.object());
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            assertThat(r.commands(Command.Kind.ASSIGN)).isEmpty();

            await(dev.kin().robots().resume("K5"));
            r.awaitCommand(Command.Kind.RESUME, MAX);
            String taskId = r.awaitCommand(Command.Kind.ASSIGN, MAX).getTaskId();
            r.done(taskId, null);
            assertThat(await(dev.kin().workflows().awaitResult(instance, MAX)).status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        }

        // A robot that says it is paused when the server has no pause for it is told to resume.
        try (TestRobot r = robot("K6").capabilities("tk-pause-2").paused(true).connect(channel).awaitWelcome(MAX)) {
            r.awaitCommand(Command.Kind.RESUME, MAX);
            waitUntil(() -> !r.paused());
            RobotView view = await(dev.kin().robots().view("K6"));
            assertThat(view.paused()).isFalse();
        }
    }

    @Test
    void aWrongTokenIsRefused() {
        try (TestRobot r = TestRobot.named("K7").fleet("amr").token("wrong").connect(channel)) {
            waitUntil(() -> r.closedWith() != null);
            assertThat(r.closedWith().getCode()).isEqualTo(io.grpc.Status.Code.UNAUTHENTICATED);
        }
    }
}
