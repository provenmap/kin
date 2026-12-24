package com.provenmap.durableagents;

import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.trigger.Cron;
import com.provenmap.durableagents.trigger.Trigger;
import com.provenmap.durableagents.trigger.internal.ScheduleEntity;
import com.provenmap.durableagents.workflow.PublishResult;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.TestSupport.waitUntil;
import static com.provenmap.durableagents.model.ScriptedModelGateway.lastUserText;
import static org.assertj.core.api.Assertions.assertThat;

/** Participants phase 2: event and schedule triggers. */
class TriggerTest {

    /** A clock the test moves by hand. */
    static final class MutableClock extends Clock {
        final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            now = new AtomicReference<>(start);
        }

        void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    static ActorTestKit kit;
    static DurableAgents runtime;
    static JournalRecorder journal;
    static final List<String> sessionInputs = new CopyOnWriteArrayList<>();
    static final MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:15:00Z"));

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = JournalRecorder.install(kit.system());
        runtime = DurableAgents.builder(kit.system())
                .clock(clock)
                .modelGateway(new ScriptedModelGateway(r -> {
                    sessionInputs.add(lastUserText(r));
                    return ScriptedModelGateway.reply(r, "noted");
                }))
                .agent(AgentDefinition.builder("tr-assistant", "1").prompt("a", "1", "Note the event.").model("test").build())
                .trigger(Trigger.onEvent("tr-parcel").startWorkflow("tr-flow").instanceId("'return-' & key")
                        .input("{'parcel': payload.parcel}").build())
                .trigger(Trigger.onEvent("tr-question").startSession("tr-assistant").sessionId("'customer-' & key").build())
                .trigger(Trigger.every(Duration.ofHours(1)).named("tr-catchup").startWorkflow("tr-flow")
                        .missedRuns(Trigger.MissedRuns.RUN_ONCE).build())
                .trigger(Trigger.every(Duration.ofHours(1)).named("tr-skip").startWorkflow("tr-flow")
                        .missedRuns(Trigger.MissedRuns.SKIP).build())
                .start();
        PublishResult r = await(runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"tr-flow","start":"wait","nodes":[
                  {"id":"wait","type":"event","event":"tr-never","correlation":"instance.id","next":"done"},
                  {"id":"done","type":"end"}]}"""), "test"));
        assertThat(r.published()).isTrue();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static long startedEvents(String instance) {
        return journal.forPrefix("durable-agents-workflow|" + instance).stream()
                .filter(w -> w.event().getClass().getSimpleName().equals("WorkflowStarted")).count();
    }

    @Test
    void anEventStartsOneWorkflowEvenWhenPublishedTwice() {
        await(runtime.workflows().publishEvent("tr-parcel", "R-1", Json.object().put("parcel", "P-9")));
        await(runtime.workflows().publishEvent("tr-parcel", "R-1", Json.object().put("parcel", "P-9")));
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().status("return-R-1")).status() == WorkflowStatus.Status.RUNNING);
        assertThat(startedEvents("return-R-1")).isEqualTo(1);
        WorkflowStatus st = await(runtime.workflows().status("return-R-1"));
        assertThat(st.startedBy()).isEqualTo("trigger:tr-parcel->tr-flow");
        assertThat(await(runtime.workflows().details("return-R-1")).state().path("parcel").asText()).isEqualTo("P-9");

        // startedBy survives recovery.
        runtime.workflows().simulateCrash("return-R-1");
        TaskNodeTest.sleep(800);
        assertThat(await(runtime.workflows().status("return-R-1")).startedBy()).isEqualTo("trigger:tr-parcel->tr-flow");
    }

    @Test
    void anEventStartsASessionWithTheEventAsInput() {
        await(runtime.workflows().publishEvent("tr-question", "C-7", Json.object().put("text", "where is my parcel")));
        waitUntil(Duration.ofSeconds(5), () -> sessionInputs.stream().anyMatch(s -> s.contains("where is my parcel")));
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.agents().view("tr-assistant", "customer-C-7")).historyItems() > 0);
    }

    @Test
    void missedRunsAreRunOnceOrSkippedAndARunIsNeverFiredTwice() {
        Instant slot = Instant.parse("2026-12-15T11:00:00Z");
        var catchup = runtime.services().sharding().entityRefFor(ScheduleEntity.TYPE_KEY, "tr-catchup");
        var skip = runtime.services().sharding().entityRefFor(ScheduleEntity.TYPE_KEY, "tr-skip");
        catchup.tell(new ScheduleEntity.Tick(slot));
        skip.tell(new ScheduleEntity.Tick(slot));
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().schedule("tr-catchup")).runs() == 1
                && await(runtime.workflows().schedule("tr-skip")).runs() == 1);
        String first = "tr-catchup|" + slot;
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().status(first)).status() == WorkflowStatus.Status.RUNNING);
        assertThat(await(runtime.workflows().status(first)).startedBy()).isEqualTo("trigger:tr-catchup");

        // The same run again, as after a restart between persisting and starting: nothing new.
        catchup.tell(new ScheduleEntity.Tick(slot));
        TaskNodeTest.sleep(300);
        assertThat(await(runtime.workflows().schedule("tr-catchup")).runs()).isEqualTo(1);
        assertThat(startedEvents(first)).isEqualTo(1);

        // The cluster was "down" for three hours and twenty minutes.
        clock.advance(Duration.ofMinutes(3 * 60 + 65));
        catchup.tell(new ScheduleEntity.Wake());
        skip.tell(new ScheduleEntity.Wake());
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().schedule("tr-catchup")).runs() == 2);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().schedule("tr-skip")).skipped() == 1);
        assertThat(await(runtime.workflows().schedule("tr-catchup")).lastSlot()).isEqualTo(Instant.parse("2026-12-15T14:00:00Z"));
        assertThat(await(runtime.workflows().schedule("tr-skip")).runs()).isEqualTo(1);
        // Waking again changes nothing.
        catchup.tell(new ScheduleEntity.Wake());
        TaskNodeTest.sleep(300);
        assertThat(await(runtime.workflows().schedule("tr-catchup")).runs()).isEqualTo(2);
        assertThat(await(runtime.workflows().schedule("tr-catchup")).next()).isEqualTo(Instant.parse("2026-12-15T15:00:00Z"));
    }

    @Test
    void aScheduleFiresOnTime() throws Exception {
        ActorTestKit kit2 = TestSupport.testKit();
        try {
            DurableAgents rt = DurableAgents.builder(kit2.system())
                    .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                    .trigger(Trigger.every(Duration.ofMillis(400)).named("tr-fast").startWorkflow("tr-flow2").build())
                    .start();
            await(rt.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"tr-flow2","start":"done","nodes":[{"id":"done","type":"end"}]}"""), "test"));
            waitUntil(Duration.ofSeconds(5), () -> await(rt.workflows().schedule("tr-fast")).runs() >= 3);
            ScheduleEntity.State st = await(rt.workflows().schedule("tr-fast"));
            assertThat(st.lastSlot().toEpochMilli() % 400).isZero();
            String id = "tr-fast|" + st.lastSlot();
            waitUntil(Duration.ofSeconds(5), () -> await(rt.workflows().status(id)).status() == WorkflowStatus.Status.COMPLETED);
        } finally {
            kit2.shutdownTestKit();
        }
    }

    @Test
    void cronFindsTheNextMatchingMinute() {
        assertThat(Cron.parse("0 2 * * *").next(Instant.parse("2026-12-15T10:15:00Z"))).isEqualTo(Instant.parse("2026-12-16T02:00:00Z"));
        assertThat(Cron.parse("*/15 * * * *").next(Instant.parse("2026-12-15T10:15:00Z"))).isEqualTo(Instant.parse("2026-12-15T10:30:00Z"));
        assertThat(Cron.parse("30 9 * * 1-5").next(Instant.parse("2026-12-19T10:00:00Z"))) // a Saturday
                .isEqualTo(Instant.parse("2026-12-21T09:30:00Z"));
        assertThat(Cron.parse("0 0 1 1 *").next(Instant.parse("2026-12-15T10:15:00Z"))).isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
    }
}
