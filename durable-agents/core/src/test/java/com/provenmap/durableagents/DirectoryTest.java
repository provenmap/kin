package com.provenmap.durableagents;

import com.typesafe.config.ConfigFactory;
import com.provenmap.durableagents.inbox.HumanTask;
import com.provenmap.durableagents.inbox.Inboxes;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.inbox.TaskIds;
import com.provenmap.durableagents.inbox.TaskInboxEntity;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.participant.Capability;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Presence;
import com.provenmap.durableagents.participant.Registration;
import com.provenmap.durableagents.participant.internal.PresenceStore;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.TestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/** Participants phase 0: the split inbox, the directory and presence. */
class DirectoryTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static JournalRecorder journal;

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = JournalRecorder.install(kit.system());
        runtime = DurableAgents.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .start();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static HumanTask task(String id, String role) {
        return new HumanTask(TaskIds.workflow("dir-" + id, "step"), HumanTask.Kind.WORKFLOW_TASK, role, "Task " + id,
                null, null, "test", Instant.now(), null, List.of());
    }

    static List<HumanTask> inbox(String inboxId) {
        return await(runtime.services().sharding().entityRefFor(TaskInboxEntity.TYPE_KEY, inboxId)
                .<TaskInboxEntity.OpenTasks>ask(TaskInboxEntity.List_::new, Duration.ofSeconds(5))).tasks();
    }

    @Test
    void tasksForDifferentRolesLandInDifferentInboxes() {
        HumanTask a = task("a", "dir-alpha");
        HumanTask b = task("b", "dir-beta");
        runtime.services().openTask(a);
        runtime.services().openTask(b);
        waitUntil(Duration.ofSeconds(5), () -> inbox(Inboxes.role("dir-alpha")).size() == 1
                && inbox(Inboxes.role("dir-beta")).size() == 1);
        assertThat(inbox(Inboxes.role("dir-alpha"))).extracting(HumanTask::taskId).containsExactly(a.taskId());
        assertThat(inbox(Inboxes.role("dir-beta"))).extracting(HumanTask::taskId).containsExactly(b.taskId());

        assertThat(await(runtime.tasks().pending("dir-alpha"))).extracting(t -> t.task().taskId()).containsExactly(a.taskId());
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending(null)).stream()
                .map(t -> t.task().taskId()).toList().containsAll(List.of(a.taskId(), b.taskId())));

        // Escalation moves the task between inboxes.
        runtime.services().escalateTask(a.taskId(), "dir-beta", null);
        waitUntil(Duration.ofSeconds(5), () -> inbox(Inboxes.role("dir-beta")).size() == 2);
        assertThat(inbox(Inboxes.role("dir-alpha"))).isEmpty();
        assertThat(await(runtime.tasks().pending("dir-beta"))).allMatch(t -> t.task().role().equals("dir-beta"));

        runtime.services().closeTask(a.taskId(), "test");
        runtime.services().closeTask(b.taskId(), "test");
        waitUntil(Duration.ofSeconds(5), () -> inbox(Inboxes.role("dir-beta")).isEmpty());
    }

    @Test
    void aTaskOfferedToAPersonIsInTheirInboxAndTheyCanDelegateIt() {
        ParticipantId ana = ParticipantId.person("dir-ana");
        ParticipantId ben = ParticipantId.person("dir-ben");
        HumanTask t = task("p", "dir-gamma").withAssignee(ana, null);
        runtime.services().openTask(t);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pendingFor(ana)).size() == 1);
        assertThat(await(runtime.tasks().pending("dir-gamma"))).isEmpty();

        assertThat(await(runtime.tasks().accept(t.taskId(), "person:dir-ben")).accepted()).isFalse();
        assertThat(await(runtime.tasks().accept(t.taskId(), "dir-ana")).accepted()).isTrue();
        assertThat(await(runtime.tasks().delegate(t.taskId(), "dir-ben", ana)).accepted()).isFalse();
        assertThat(await(runtime.tasks().delegate(t.taskId(), "person:dir-ana", ben)).accepted()).isTrue();
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pendingFor(ben)).size() == 1);
        assertThat(await(runtime.tasks().pendingFor(ana))).isEmpty();
        assertThat(await(runtime.tasks().get(t.taskId())).holder()).isEqualTo(ben);
        runtime.services().closeTask(t.taskId(), "test");
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pendingFor(ben)).isEmpty());
    }

    @Test
    void registerUpdateRetireAndFind() {
        Directory d = runtime.directory();
        ParticipantId p1 = ParticipantId.person("dir-p1");
        ParticipantId p2 = ParticipantId.person("dir-p2");
        ParticipantId bot = ParticipantId.agent("dir-bot");
        await(d.register(Registration.of(p1, Capability.of("dir-approve", Json.parse("{\"maxAmount\":500}")))));
        await(d.register(Registration.of(p2, Capability.of("dir-approve"), Capability.of("dir-pack"))));
        await(d.register(Registration.of(bot, Capability.of("dir-approve"))));
        // The same registration again changes nothing.
        int before = journal.forPrefix("durable-agents-directory").size();
        await(d.register(Registration.of(bot, Capability.of("dir-approve"))));
        assertThat(journal.forPrefix("durable-agents-directory")).hasSize(before);

        assertThat(await(d.find("dir-approve", Set.of(ParticipantId.Kind.PERSON))))
                .extracting(r -> r.id().toString()).containsExactly("person:dir-p1", "person:dir-p2");
        assertThat(await(d.find("dir-approve", null))).extracting(Registration::id).containsExactly(bot, p1, p2);
        assertThat(await(d.find("dir-pack", null))).extracting(Registration::id).containsExactly(p2);

        // Update: p1 gains a capability and a location.
        await(d.register(new Registration(p1, List.of(Capability.of("dir-approve"), Capability.of("dir-pack")), "site-2", true)));
        assertThat(await(d.find("dir-pack", null))).extracting(Registration::id).containsExactly(p1, p2);
        assertThat(await(d.get(p1)).orElseThrow().location()).isEqualTo("site-2");

        await(d.retire(p2));
        assertThat(await(d.find("dir-pack", null))).extracting(Registration::id).containsExactly(p1);
        assertThat(await(d.get(p2)).orElseThrow().active()).isFalse();
    }

    @Test
    void presenceIsNotJournaled() {
        ParticipantId p = ParticipantId.person("dir-presence");
        runtime.directory().setPresence(p, Presence.State.AVAILABLE);
        assertThat(runtime.directory().presence(p).state()).isEqualTo(Presence.State.AVAILABLE);
        runtime.directory().setPresence(p, Presence.State.AWAY);
        assertThat(runtime.directory().presence(p).state()).isEqualTo(Presence.State.AWAY);
        assertThat(runtime.directory().presence(ParticipantId.agent("any")).available()).isTrue();
        assertThat(journal.all()).noneMatch(w -> w.json().contains("dir-presence"));
    }

    @Test
    void presenceSurvivesTheLossOfOneNodeInAThreeNodeCluster() {
        var config = ConfigFactory.parseString("pekko.cluster.min-nr-of-members = 1").withFallback(TestSupport.config());
        ActorTestKit n1 = ActorTestKit.create("presence", config);
        ActorTestKit n2 = ActorTestKit.create("presence", config);
        ActorTestKit n3 = ActorTestKit.create("presence", config);
        try {
            var seed = Cluster.get(n1.system()).selfMember().address();
            for (ActorTestKit n : List.of(n1, n2, n3)) Cluster.get(n.system()).manager().tell(Join.create(seed));
            waitUntil(Duration.ofSeconds(20), () -> List.of(n1, n2, n3).stream().allMatch(n ->
                    java.util.stream.StreamSupport.stream(Cluster.get(n.system()).state().getMembers().spliterator(), false)
                            .filter(m -> m.status() == MemberStatus.up()).count() == 3));
            PresenceStore s1 = new PresenceStore(n1.system());
            PresenceStore s2 = new PresenceStore(n2.system());
            PresenceStore s3 = new PresenceStore(n3.system());
            ParticipantId robot = ParticipantId.robot("R-1");
            s2.set(robot, new Presence(Presence.State.BUSY, Instant.now(), Instant.now()));
            s2.addWork(robot, 2);
            waitUntil(Duration.ofSeconds(10), () -> s1.get(robot).state() == Presence.State.BUSY
                    && s3.get(robot).state() == Presence.State.BUSY && s3.workload(robot) == 2);

            n2.shutdownTestKit();
            waitUntil(Duration.ofSeconds(20), () -> Cluster.get(n1.system()).state().getMembers().spliterator()
                    .estimateSize() <= 3);
            assertThat(s1.get(robot).state()).isEqualTo(Presence.State.BUSY);
            assertThat(s3.workload(robot)).isEqualTo(2);
            s3.set(robot, new Presence(Presence.State.AVAILABLE, Instant.now(), Instant.now()));
            waitUntil(Duration.ofSeconds(10), () -> s1.get(robot).state() == Presence.State.AVAILABLE);
        } finally {
            n1.shutdownTestKit();
            n3.shutdownTestKit();
        }
    }
}
