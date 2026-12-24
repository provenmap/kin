package com.provenmap.durableagents;

import com.typesafe.config.ConfigFactory;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.participant.Capability;
import com.provenmap.durableagents.robot.RobotInfo;
import com.provenmap.durableagents.robot.RobotView;
import com.provenmap.durableagents.robot.SimulatedFleet;
import com.provenmap.durableagents.robot.internal.RobotEntity;
import com.provenmap.durableagents.workflow.PublishResult;
import com.provenmap.durableagents.workflow.StartOptions;
import com.provenmap.durableagents.workflow.WorkflowResult;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.TestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/** Participants phase 3: robot entities, a fleet connector, and robots as task node assignees. */
class RobotTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static JournalRecorder journal;
    static SimulatedFleet fleet;

    static RobotInfo robot(String id, String capability) {
        return new RobotInfo(id, List.of(Capability.of(capability)), "zone-a");
    }

    @BeforeAll
    static void start() {
        kit = ActorTestKit.create(ConfigFactory.parseString("durable-agents.robot-offline-queue-limit = 600ms")
                .withFallback(TestSupport.config()));
        Cluster cluster = Cluster.get(kit.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        waitUntil(Duration.ofSeconds(10), () -> cluster.selfMember().status() == MemberStatus.up());
        journal = JournalRecorder.install(kit.system());
        fleet = new SimulatedFleet(List.of(robot("A1", "rb-fault"), robot("A2", "rb-fault"), robot("B1", "rb-done"),
                robot("C1", "rb-offline"), robot("D1", "rb-telemetry"), robot("E1", "rb-stale")), Duration.ofMillis(300), null);
        runtime = DurableAgents.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(fleet.type(), fleet)
                .start();
        for (String cap : List.of("rb-fault", "rb-done")) {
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
        return journal.forPrefix("durable-agents-robot|" + id).stream()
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
        int before = journal.forPrefix("durable-agents-robot|D1").size();
        long reportsBefore = await(runtime.robots().view("D1")).reports();
        fleet.burstPositions("D1", 1000);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.robots().view("D1")).reports() >= reportsBefore + 1000);
        assertThat(journal.forPrefix("durable-agents-robot|D1")).hasSize(before);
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
}
