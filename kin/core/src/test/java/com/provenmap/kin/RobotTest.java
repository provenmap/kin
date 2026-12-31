package com.provenmap.kin;

import com.typesafe.config.ConfigFactory;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.participant.Capability;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.robot.FleetConnector;
import com.provenmap.kin.robot.RobotCommand;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.TaskUpdate;
import com.provenmap.kin.robot.RobotInfo;
import com.provenmap.kin.robot.RobotView;
import com.provenmap.kin.robot.SimulatedFleet;
import com.provenmap.kin.robot.internal.RobotEntity;
import com.provenmap.kin.workflow.PublishResult;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Participants phase 3: robot entities, a fleet connector, and robots as task node assignees. Robot infrastructure
 * phase 1: robots enrolled at run time, task updates as their own message, the silence limit and the send retry.
 */
class RobotTest {

    static ActorTestKit kit;
    static Kin runtime;
    static JournalRecorder journal;
    static SimulatedFleet fleet;
    static ManualFleet manual = new ManualFleet("manual", null);
    static ManualFleet quiet = new ManualFleet("quiet", Duration.ofMillis(400));

    public record ManualState(int reports) {}

    public record ManualReport(String note) {}

    /** A connector that lists no robot and does only what the test tells it to. */
    static final class ManualFleet implements FleetConnector<ManualReport>, RobotType<ManualState, ManualReport> {
        final String name;
        final Duration silence;
        final List<RobotCommand> sent = new CopyOnWriteArrayList<>();
        final AtomicInteger sendsToFail = new AtomicInteger();
        volatile Listener<ManualReport> listener;

        ManualFleet(String name, Duration silence) {
            this.name = name;
            this.silence = silence;
        }

        @Override public String name() { return name; }
        @Override public Class<ManualState> stateClass() { return ManualState.class; }
        @Override public Class<ManualReport> reportClass() { return ManualReport.class; }
        @Override public ManualState initialState() { return new ManualState(0); }
        @Override public ManualState apply(ManualState s, ManualReport r) { return new ManualState(s.reports() + 1); }
        @Override public Optional<TaskUpdate> taskUpdate(ManualReport r) { return Optional.empty(); }
        @Override public List<RobotInfo> robots() { return List.of(); }
        @Override public Duration silenceLimit() { return silence; }
        @Override public void subscribe(Listener<ManualReport> l) { listener = l; }

        @Override
        public CompletionStage<Void> send(RobotCommand command) {
            sent.add(command);
            if (sendsToFail.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                return CompletableFuture.failedFuture(new IllegalStateException("link down"));
            }
            return CompletableFuture.completedFuture(null);
        }

        List<RobotCommand> sentTo(String robotId, RobotCommand.Kind kind) {
            return sent.stream().filter(c -> c.robotId().equals(robotId) && c.kind() == kind).toList();
        }
    }

    static RobotInfo robot(String id, String capability) {
        return new RobotInfo(id, List.of(Capability.of(capability)), "zone-a");
    }

    @BeforeAll
    static void start() {
        kit = ActorTestKit.create(ConfigFactory.parseString("""
                kin.robot-offline-queue-limit = 600ms
                kin.robot-send-retry-interval = 100ms
                kin.task-wait-interval = 100ms
                """).withFallback(TestSupport.config()));
        Cluster cluster = Cluster.get(kit.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        waitUntil(Duration.ofSeconds(10), () -> cluster.selfMember().status() == MemberStatus.up());
        journal = JournalRecorder.install(kit.system());
        fleet = new SimulatedFleet(List.of(robot("A1", "rb-fault"), robot("A2", "rb-fault"), robot("B1", "rb-done"),
                robot("C1", "rb-offline"), robot("D1", "rb-telemetry"), robot("E1", "rb-stale")), Duration.ofMillis(300), null);
        runtime = Kin.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(fleet.type(), fleet)
                .fleet(manual, manual)
                .fleet(quiet, quiet)
                .start();
        PublishResult waits = await(runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"rb-pause-flow","start":"shelve","nodes":[
                  {"id":"shelve","type":"task","role":"rb-pause-desk",
                   "assignTo":{"capability":"rb-pause","kinds":["robot"],"waitForFree":true},"next":"done"},
                  {"id":"done","type":"end","result":"state.shelve"}]}"""), "test"));
        assertThat(waits.published()).as(waits.validation().toString()).isTrue();
        for (String cap : List.of("rb-fault", "rb-done", "rb-enrol", "rb-retire", "rb-milestone")) {
            PublishResult r = await(runtime.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"%s-flow","start":"shelve","nodes":[
                      {"id":"shelve","type":"task","assignTo":{"capability":"%s","kinds":["robot"]},
                       "retry":{"maxAttempts":3,"backoff":"PT0.1S"},"next":"done"},
                      {"id":"done","type":"end","result":"state.shelve"}]}""".formatted(cap, cap)), "test"));
            assertThat(r.published()).as(r.validation().toString()).isTrue();
        }
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().all()).stream().allMatch(RobotView::online));
    }

    @AfterAll
    static void stop() {
        fleet.stop();
        kit.shutdownTestKit();
    }

    static List<JournalRecorder.Written> robotEvents(String id, String type) {
        return journal.forPrefix("kin-robot|" + id).stream()
                .filter(w -> w.event().getClass().getSimpleName().equals(type)).toList();
    }

    @Test
    void aTaskIsDoneOnlyAfterTheRobotReportsDoneAndRepeatedUpdatesAreIgnored() {
        await(runtime.workflows().start("rb-done-flow", "rb-done-1", Json.object(), StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> "SENT".equals(await(runtime.robots().view("B1")).taskStatus()));
        assertThat(await(runtime.workflows().status("rb-done-1")).status()).isEqualTo(WorkflowStatus.Status.RUNNING);
        assertThat(robotEvents("B1", "TaskDone")).isEmpty();
        WorkflowResult r = await(runtime.workflows().awaitResult("rb-done-1", Duration.ofSeconds(5)));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("by").asText()).isEqualTo("robot:B1");
        assertThat(robotEvents("B1", "TaskDone")).hasSize(1);

        fleet.repeatLastTaskReport("B1");
        fleet.repeatLastTaskReport("B1");
        TaskNodeTest.sleep(300);
        assertThat(robotEvents("B1", "TaskDone")).hasSize(1);
    }

    @Test
    void aFaultMidTaskGivesTheTaskToAnotherRobotAndTheWorkIsRecordedOnce() {
        fleet.faultNext("A1");
        await(runtime.workflows().start("rb-fault-flow", "rb-fault-1", Json.object(), StartOptions.defaults()));
        WorkflowResult r = await(runtime.workflows().awaitResult("rb-fault-1", Duration.ofSeconds(10)));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("by").asText()).isEqualTo("robot:A2");
        assertThat(robotEvents("A1", "TaskFailed")).hasSize(1);
        assertThat(robotEvents("A1", "TaskDone")).isEmpty();
        assertThat(robotEvents("A2", "TaskDone")).hasSize(1);
        WorkflowStatus st = await(runtime.workflows().status("rb-fault-1"));
        assertThat(st.steps().get(0).attempt()).isEqualTo(1);
    }

    @Test
    void aCommandForAnOfflineRobotIsQueuedAndSentOnReconnectOrExpires() {
        fleet.goOffline("C1");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.robots().view("C1")).online());
        var c1 = runtime.services().sharding().entityRefFor(RobotEntity.TYPE_KEY, "C1");
        c1.tell(new RobotEntity.AssignTask("rb-q-1", "rb-no-such-instance", "s#1", 0, "rb-offline", Json.object()));
        waitUntil(Duration.ofSeconds(5), () -> "QUEUED".equals(await(runtime.robots().view("C1")).taskStatus()));
        fleet.comeOnline("C1");
        waitUntil(Duration.ofSeconds(5), () -> robotEvents("C1", "TaskDone").size() == 1);
        assertThat(robotEvents("C1", "TaskSent")).hasSize(1);

        fleet.goOffline("C1");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.robots().view("C1")).online());
        c1.tell(new RobotEntity.AssignTask("rb-q-2", "rb-no-such-instance", "s#1", 0, "rb-offline", Json.object()));
        waitUntil(Duration.ofSeconds(5), () -> robotEvents("C1", "TaskFailed").size() == 1);
        assertThat(robotEvents("C1", "TaskFailed").get(0).json()).contains("ROBOT_OFFLINE");
        assertThat(await(runtime.robots().view("C1")).taskId()).isNull();
        fleet.comeOnline("C1");
    }

    @Test
    void aThousandPositionReportsWriteNothingToTheJournal() {
        int before = journal.forPrefix("kin-robot|D1").size();
        long reportsBefore = await(runtime.robots().view("D1")).reports();
        fleet.burstPositions("D1", 1000);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("D1")).reports() >= reportsBefore + 1000);
        assertThat(journal.forPrefix("kin-robot|D1")).hasSize(before);
        assertThat(await(runtime.robots().view("D1")).state().path("y").asDouble()).isGreaterThan(9.9);
    }

    @Test
    void afterARestartTheLastSavedStateIsShownAsStaleUntilTheNextReport() {
        fleet.burstPositions("E1", 50);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("E1")).reports() >= 50);
        double y = await(runtime.robots().view("E1")).state().path("y").asDouble();
        fleet.goOffline("E1"); // a journaled event: the snapshot taken with it holds the last position
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.robots().view("E1")).online());
        runtime.robots().simulateCrash("E1");
        TaskNodeTest.sleep(500);
        waitUntil(Duration.ofSeconds(5), () -> {
            try {
                return await(runtime.robots().view("E1")).stale();
            } catch (AssertionError e) {
                return false;
            }
        });
        RobotView v = await(runtime.robots().view("E1"));
        assertThat(v.stale()).isTrue();
        assertThat(v.state().path("y").asDouble()).isEqualTo(y);
        fleet.comeOnline("E1");
        fleet.burstPositions("E1", 1);
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.robots().view("E1")).stale());
    }

    @Test
    void aRobotEnrolledAtRunTimeTakesATaskAndItsDoneUpdateIsAcknowledgedAfterItIsRecorded() {
        await(runtime.robots().enrol("manual", robot("M1", "rb-enrol")));
        assertThat(robotEvents("M1", "Enrolled")).hasSize(1);
        await(runtime.robots().enrol("manual", robot("M1", "rb-enrol")));
        assertThat(robotEvents("M1", "Enrolled")).hasSize(1);
        manual.listener.onConnection("M1", true);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("M1")).online());
        assertThat(await(runtime.robots().all())).extracting(RobotView::id).contains("M1", "B1");
        assertThat(await(runtime.robots().view("M1")).type()).isEqualTo("manual");

        await(runtime.workflows().start("rb-enrol-flow", "rb-enrol-1", Json.object(), StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> !manual.sentTo("M1", RobotCommand.Kind.ASSIGN).isEmpty());
        String taskId = manual.sentTo("M1", RobotCommand.Kind.ASSIGN).get(0).taskId();
        await(manual.listener.onTaskUpdate("M1", new TaskUpdate(taskId, TaskUpdate.Status.PROGRESS, null)));
        assertThat(await(runtime.workflows().status("rb-enrol-1")).status()).isEqualTo(WorkflowStatus.Status.RUNNING);

        await(manual.listener.onTaskUpdate("M1", new TaskUpdate(taskId, TaskUpdate.Status.DONE, Json.object().put("temperature", 41))));
        // The stage completed, so the event is already in the journal.
        assertThat(robotEvents("M1", "TaskDone")).hasSize(1);
        WorkflowResult r = await(runtime.workflows().awaitResult("rb-enrol-1", Duration.ofSeconds(5)));
        assertThat(r.result().path("by").asText()).isEqualTo("robot:M1");
        assertThat(r.result().path("data").path("temperature").asInt()).isEqualTo(41);

        // The robot did not get the acknowledgement and sends the update again: acknowledged, recorded once.
        await(manual.listener.onTaskUpdate("M1", new TaskUpdate(taskId, TaskUpdate.Status.DONE, Json.object().put("temperature", 41))));
        assertThat(robotEvents("M1", "TaskDone")).hasSize(1);
    }

    @Test
    void aRobotThatReconnectsWithoutItsTaskGetsItAgainAndATaskTheEntityClosedIsCancelled() {
        await(runtime.robots().enrol("manual", robot("M5", "rb-merge")));
        manual.listener.onConnected("M5", List.of(), false);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("M5")).online());
        var m5 = runtime.services().sharding().entityRefFor(RobotEntity.TYPE_KEY, "M5");
        m5.tell(new RobotEntity.AssignTask("rb-m-1", "rb-no-such-instance", "s#1", 0, "rb-merge", Json.object()));
        waitUntil(Duration.ofSeconds(5), () -> robotEvents("M5", "TaskSent").size() == 1);

        // The robot restarted and lost the task: the same command is sent again.
        manual.listener.onConnected("M5", List.of(), false);
        waitUntil(Duration.ofSeconds(5), () -> manual.sentTo("M5", RobotCommand.Kind.ASSIGN).size() == 2);
        List<RobotCommand> sent = manual.sentTo("M5", RobotCommand.Kind.ASSIGN);
        assertThat(sent.get(1).idempotencyKey()).isEqualTo(sent.get(0).idempotencyKey());
        assertThat(robotEvents("M5", "TaskSent")).hasSize(1);

        // It reconnects holding the task and one the entity never gave it: nothing is sent again, the other is cancelled.
        manual.listener.onConnected("M5", List.of("rb-m-1", "rb-m-old"), false);
        waitUntil(Duration.ofSeconds(5), () -> !manual.sentTo("M5", RobotCommand.Kind.CANCEL).isEmpty());
        assertThat(manual.sentTo("M5", RobotCommand.Kind.CANCEL)).extracting(RobotCommand::taskId).containsExactly("rb-m-old");
        assertThat(manual.sentTo("M5", RobotCommand.Kind.ASSIGN)).hasSize(2);
        await(manual.listener.onTaskUpdate("M5", new TaskUpdate("rb-m-1", TaskUpdate.Status.DONE, null)));
        assertThat(robotEvents("M5", "TaskDone")).hasSize(1);
    }

    @Test
    void milestonesAreRecordedOnceAndReachTheWorkflowInTheStepResult() {
        await(runtime.robots().enrol("manual", robot("M6", "rb-milestone")));
        manual.listener.onConnected("M6", List.of(), false);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("M6")).online());
        await(runtime.workflows().start("rb-milestone-flow", "rb-milestone-1", Json.object(), StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> !manual.sentTo("M6", RobotCommand.Kind.ASSIGN).isEmpty());
        String taskId = manual.sentTo("M6", RobotCommand.Kind.ASSIGN).get(0).taskId();

        TaskUpdate atRack = new TaskUpdate(taskId, TaskUpdate.Status.MILESTONE, Json.object().put("stage", "at-rack"));
        await(manual.listener.onTaskUpdate("M6", atRack));
        await(manual.listener.onTaskUpdate("M6", atRack));   // sent again after a lost acknowledgement
        await(manual.listener.onTaskUpdate("M6", new TaskUpdate(taskId, TaskUpdate.Status.MILESTONE, Json.object().put("stage", "scanned"))));
        assertThat(robotEvents("M6", "TaskMilestone")).hasSize(2);
        // With update ids, two milestones sent again together after lost acknowledgements are both repeats.
        TaskUpdate one = new TaskUpdate(taskId, TaskUpdate.Status.MILESTONE, Json.object().put("stage", "one"), "u-1");
        TaskUpdate two = new TaskUpdate(taskId, TaskUpdate.Status.MILESTONE, Json.object().put("stage", "two"), "u-2");
        for (TaskUpdate u : List.of(one, two, one, two)) await(manual.listener.onTaskUpdate("M6", u));
        assertThat(robotEvents("M6", "TaskMilestone")).hasSize(4);
        assertThat(await(runtime.robots().view("M6")).milestones()).extracting(m -> m.path("stage").asText())
                .containsExactly("at-rack", "scanned", "one", "two");

        await(manual.listener.onTaskUpdate("M6", new TaskUpdate(taskId, TaskUpdate.Status.DONE, Json.object().put("ok", true))));
        WorkflowResult r = await(runtime.workflows().awaitResult("rb-milestone-1", Duration.ofSeconds(5)));
        assertThat(r.result().path("milestones")).hasSize(4);
        assertThat(r.result().path("milestones").get(1).path("detail").path("stage").asText()).isEqualTo("scanned");
        assertThat(r.result().path("milestones").get(0).path("at").asText()).isNotBlank();
    }

    @Test
    void aPausedRobotGetsPauseAndNoNewTaskAndAWaitingTaskReachesItAfterResume() {
        await(runtime.robots().enrol("manual", robot("M7", "rb-pause")));
        manual.listener.onConnected("M7", List.of(), false);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("M7")).online());

        manual.sendsToFail.set(1);
        await(runtime.robots().pause("M7"));
        // The first send failed; the same command is sent again.
        waitUntil(Duration.ofSeconds(5), () -> manual.sentTo("M7", RobotCommand.Kind.PAUSE).size() == 2);
        assertThat(manual.sentTo("M7", RobotCommand.Kind.PAUSE)).extracting(RobotCommand::idempotencyKey).containsOnly("M7/pause#1");
        assertThat(await(runtime.robots().view("M7")).paused()).isTrue();
        assertThat(runtime.directory().presence(ParticipantId.robot("M7")).state()).isEqualTo(com.provenmap.kin.participant.Presence.State.AWAY);
        assertThat(robotEvents("M7", "PauseChanged")).hasSize(1);

        // waitForFree: the task waits for the robot; it does not go to the role inbox.
        await(runtime.workflows().start("rb-pause-flow", "rb-pause-1", Json.object(), StartOptions.defaults()));
        TaskNodeTest.sleep(500);
        assertThat(manual.sentTo("M7", RobotCommand.Kind.ASSIGN)).isEmpty();
        assertThat(await(runtime.tasks().pending("rb-pause-desk"))).isEmpty();

        // A robot that reconnects while paused is told again.
        manual.listener.onConnected("M7", List.of(), false);
        waitUntil(Duration.ofSeconds(5), () -> manual.sentTo("M7", RobotCommand.Kind.PAUSE).size() == 3);

        await(runtime.robots().resume("M7"));
        waitUntil(Duration.ofSeconds(5), () -> manual.sentTo("M7", RobotCommand.Kind.RESUME).size() == 1);
        waitUntil(Duration.ofSeconds(5), () -> !manual.sentTo("M7", RobotCommand.Kind.ASSIGN).isEmpty());
        String taskId = manual.sentTo("M7", RobotCommand.Kind.ASSIGN).get(0).taskId();
        await(manual.listener.onTaskUpdate("M7", new TaskUpdate(taskId, TaskUpdate.Status.DONE, null)));
        assertThat(await(runtime.workflows().awaitResult("rb-pause-1", Duration.ofSeconds(5))).result().path("by").asText())
                .isEqualTo("robot:M7");
    }

    @Test
    void enrollingARobotOfAnUnknownTypeFails() {
        assertThat(runtime.robots().enrol("no-such-type", robot("X1", "rb-enrol")).toCompletableFuture())
                .failsWithin(Duration.ofSeconds(1)).withThrowableThat().withMessageContaining("no-such-type");
    }

    @Test
    void aRetiredRobotIsNotChosenAgainAndItsTaskGoesToAnotherRobot() {
        await(runtime.robots().enrol("manual", robot("M3", "rb-retire")));
        manual.listener.onConnection("M3", true);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("M3")).online());
        await(runtime.workflows().start("rb-retire-flow", "rb-retire-1", Json.object(), StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> !manual.sentTo("M3", RobotCommand.Kind.ASSIGN).isEmpty());
        waitUntil(Duration.ofSeconds(5), () -> robotEvents("M3", "TaskSent").size() == 1);

        await(runtime.robots().enrol("manual", robot("M4", "rb-retire")));
        manual.listener.onConnection("M4", true);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("M4")).online());
        await(runtime.robots().retire("M3"));
        assertThat(robotEvents("M3", "TaskFailed").get(0).json()).contains("ROBOT_RETIRED");
        assertThat(manual.sentTo("M3", RobotCommand.Kind.CANCEL)).isNotEmpty();
        assertThat(await(runtime.directory().get(ParticipantId.robot("M3"))).orElseThrow().active()).isFalse();

        waitUntil(Duration.ofSeconds(5), () -> !manual.sentTo("M4", RobotCommand.Kind.ASSIGN).isEmpty());
        String taskId = manual.sentTo("M4", RobotCommand.Kind.ASSIGN).get(0).taskId();
        await(manual.listener.onTaskUpdate("M4", new TaskUpdate(taskId, TaskUpdate.Status.DONE, null)));
        WorkflowResult r = await(runtime.workflows().awaitResult("rb-retire-1", Duration.ofSeconds(5)));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("by").asText()).isEqualTo("robot:M4");
    }

    @Test
    void anOnlineRobotThatSendsNothingForTheSilenceLimitGoesOffline() {
        await(runtime.robots().enrol("quiet", robot("Q1", "rb-quiet")));
        quiet.listener.onConnection("Q1", true);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("Q1")).online());
        for (int i = 0; i < 10; i++) {
            quiet.listener.onHeartbeat("Q1");
            TaskNodeTest.sleep(100);
        }
        // A second of heartbeats, more than twice the 400 ms limit: still online.
        assertThat(await(runtime.robots().view("Q1")).online()).isTrue();
        assertThat(robotEvents("Q1", "WentOffline")).isEmpty();

        waitUntil(Duration.ofSeconds(3), () -> !await(runtime.robots().view("Q1")).online());
        assertThat(robotEvents("Q1", "WentOffline")).hasSize(1);
        assertThat(runtime.directory().presence(ParticipantId.robot("Q1")).state().name()).isEqualTo("OFFLINE");

        quiet.listener.onHeartbeat("Q1");
        waitUntil(Duration.ofSeconds(3), () -> await(runtime.robots().view("Q1")).online());
    }

    @Test
    void aSendThatFailsWhileTheRobotIsOnlineIsTriedAgainAndGivesUpAfterTheQueueLimit() {
        await(runtime.robots().enrol("manual", robot("M2", "rb-retry")));
        manual.listener.onConnection("M2", true);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("M2")).online());
        var m2 = runtime.services().sharding().entityRefFor(RobotEntity.TYPE_KEY, "M2");

        manual.sendsToFail.set(2);
        m2.tell(new RobotEntity.AssignTask("rb-r-1", "rb-no-such-instance", "s#1", 0, "rb-retry", Json.object()));
        waitUntil(Duration.ofSeconds(5), () -> robotEvents("M2", "TaskSent").size() == 1);
        List<RobotCommand> tries = manual.sentTo("M2", RobotCommand.Kind.ASSIGN);
        assertThat(tries).hasSize(3);
        assertThat(tries).extracting(RobotCommand::idempotencyKey).containsOnly(tries.get(0).idempotencyKey());
        await(manual.listener.onTaskUpdate("M2", new TaskUpdate("rb-r-1", TaskUpdate.Status.DONE, null)));

        manual.sendsToFail.set(1000);
        m2.tell(new RobotEntity.AssignTask("rb-r-2", "rb-no-such-instance", "s#1", 0, "rb-retry", Json.object()));
        waitUntil(Duration.ofSeconds(5), () -> robotEvents("M2", "TaskFailed").size() == 1);
        manual.sendsToFail.set(0);
        assertThat(robotEvents("M2", "TaskFailed").get(0).json()).contains("ROBOT_OFFLINE");
        assertThat(await(runtime.robots().view("M2")).taskId()).isNull();
    }
}
