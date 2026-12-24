package guides;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.participant.AssignmentPolicy;
import com.provenmap.durableagents.participant.Capability;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Person;
import com.provenmap.durableagents.participant.Presence;
import com.provenmap.durableagents.participant.StaticPersonDirectory;
import com.provenmap.durableagents.robot.RobotInfo;
import com.provenmap.durableagents.robot.SimulatedFleet;
import com.provenmap.durableagents.trigger.Trigger;
import com.provenmap.durableagents.workflow.ExternalTask;
import com.provenmap.durableagents.workflow.WorkflowResult;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Snippets for the workflow, people, trigger and robot guides. */
class WorkGuideTest {

    static final List<ExternalTask> sent = new CopyOnWriteArrayList<>();
    static ActorTestKit kit;
    static DurableAgents runtime;

    @BeforeAll
    static void start() throws Exception {
        kit = TestRuntime.kit();
        // docs:start:people
        StaticPersonDirectory people = StaticPersonDirectory.of(
                new Person("asha", "Asha", List.of(
                        Capability.of("approve-refund", Json.object().put("maxAmount", 80))), "desk"),
                new Person("chen", "Chen", List.of(
                        Capability.of("approve-refund", Json.object().put("maxAmount", 1000))), "desk"));
        // docs:end:people

        // docs:start:participants
        runtime = DurableAgents.builder(kit.system())
                .singleNode()
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .people(people)
                .assignmentPolicy(AssignmentPolicy.NO_AGENTS)
                .fleet(SimulatedFleet.TYPE, new SimulatedFleet(
                        List.of(new RobotInfo("shelf-bot-1", List.of(Capability.of("shelve")), "warehouse")),
                        Duration.ofMillis(200), null))
                .externalTasks("carrier", task -> {
                    sent.add(task);                                 // hand it to the outside system
                    return CompletableFuture.completedFuture(null); // done when accepted, not when finished
                })
                // docs:end:participants
                // docs:start:triggers
                .trigger(Trigger.onEvent("return-requested").named("return-requested")
                        .startWorkflow("review-refund")
                        .instanceId("'return-' & key")
                        .input("payload")
                        .subject("payload.customerId")
                        .build())
                .trigger(Trigger.cron("0 6 * * *").named("morning-check")
                        .startWorkflow("shelve")
                        .missedRuns(Trigger.MissedRuns.RUN_ONCE)
                        .build())
                // docs:end:triggers
                .start();
        publish("""
                {"schemaVersion":"1","id":"review-refund","start":"review","nodes":[
                  {"id":"review","type":"task","title":"Approve a refund",
                   "assignTo":{"capability":"approve-refund","kinds":["person"],"when":"input.amount <= limits.maxAmount"},
                   "input":"{'amount': input.amount}","next":"done"},
                  {"id":"done","type":"end","result":"{'decision': state.review.decision}"}]}""");
        publish("""
                {"schemaVersion":"1","id":"shelve","start":"shelve","nodes":[
                  {"id":"shelve","type":"task","assignTo":{"capability":"shelve","kinds":["robot"]},"input":"{'sku':'S-1'}","next":"done"},
                  {"id":"done","type":"end"}]}""");
        publish("""
                {"schemaVersion":"1","id":"pickup","start":"pickup","nodes":[
                  {"id":"pickup","type":"external","system":"carrier","input":"{'orderId': input.orderId}","next":"received"},
                  {"id":"received","type":"event","event":"parcel-received","correlation":"input.orderId","next":"done"},
                  {"id":"done","type":"end","result":"{'tracking': state.pickup.tracking}"}]}""");
    }

    static void publish(String spec) throws Exception {
        var r = await(runtime.workflows().publish(Json.parse(spec), "test"));
        assertThat(r.published()).as(String.valueOf(r.validation())).isTrue();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    static PendingTask firstTask(ParticipantId who) throws Exception {
        for (int i = 0; i < 100; i++) {
            List<PendingTask> open = await(runtime.tasks().pendingFor(who));
            if (!open.isEmpty()) return open.get(0);
            Thread.sleep(50);
        }
        throw new AssertionError("No task for " + who);
    }

    @Test
    void anEventStartsAReviewOnce() throws Exception {
        // docs:start:presence
        runtime.directory().setPresence(ParticipantId.person("chen"), Presence.State.AVAILABLE);
        // docs:end:presence
        var order = Json.object().put("amount", 300).put("customerId", "C-1");
        // docs:start:publish-event
        runtime.workflows().publishEvent("return-requested", "R-1042", order);
        // docs:end:publish-event
        runtime.workflows().publishEvent("return-requested", "R-1042", order);

        PendingTask task = firstTask(ParticipantId.person("chen"));   // 300 is above Asha's limit
        // docs:start:decide
        runtime.tasks().decide(task.task().taskId(), Decision.approve("person:chen"));
        // docs:end:decide
        WorkflowResult r = await(runtime.workflows().awaitResult("return-R-1042", Duration.ofSeconds(10)));
        assertThat(r.result().path("decision").asText()).isEqualTo("APPROVE");
    }

    @Test
    void aRobotTakesATask() throws Exception {
        await(runtime.workflows().start("shelve", "shelve-1", Json.object(), com.provenmap.durableagents.workflow.StartOptions.defaults()));
        assertThat(await(runtime.workflows().awaitResult("shelve-1", Duration.ofSeconds(10))).status())
                .isEqualTo(WorkflowStatus.Status.COMPLETED);
    }

    @Test
    void anOutsideSystemReportsBack() throws Exception {
        await(runtime.workflows().start("pickup", "pickup-1", Json.object().put("orderId", "R-7"),
                com.provenmap.durableagents.workflow.StartOptions.defaults()));
        for (int i = 0; i < 100 && sent.isEmpty(); i++) Thread.sleep(50);
        String taskId = sent.get(0).taskId();
        // docs:start:external-done
        runtime.workflows().completeExternalTask(taskId, Json.object().put("tracking", "TR-99"));
        // docs:end:external-done
        for (int i = 0; i < 100; i++) {
            if (await(runtime.workflows().publishEvent("parcel-received", "R-7", Json.object())) > 0) break;
            Thread.sleep(50);
        }
        assertThat(await(runtime.workflows().awaitResult("pickup-1", Duration.ofSeconds(10))).result().path("tracking").asText())
                .isEqualTo("TR-99");
    }
}
