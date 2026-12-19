package io.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.agent.CallContext;
import io.durableagents.agent.Overrides;
import io.durableagents.agent.ReplyTarget;
import io.durableagents.agent.TurnResult;
import io.durableagents.agent.internal.SessionCommand;
import io.durableagents.agent.internal.SessionEvent;
import io.durableagents.agent.internal.SessionState;
import io.durableagents.json.Json;
import io.durableagents.robot.internal.RobotEntity;
import io.durableagents.workflow.internal.WorkflowCommand;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.serialization.Serialization;
import org.apache.pekko.serialization.SerializationExtension;
import org.apache.pekko.serialization.Serializers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Messages and state that cross nodes or the journal. In-process tests send messages as objects, so they miss what
 * Jackson does on the way: a null {@code JsonNode} field comes back as a JSON null node.
 */
class SerializationTest {

    static ActorTestKit kit;
    static Serialization serialization;

    @BeforeAll
    static void start() {
        kit = ActorTestKit.create(TestSupport.config());
        serialization = SerializationExtension.get(kit.system().classicSystem());
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    @SuppressWarnings("unchecked")
    static <T> T roundTrip(T value) {
        byte[] bytes = serialization.serialize(value).get();
        var serializer = serialization.findSerializerFor(value);
        String manifest = Serializers.manifestFor(serializer, value);
        return (T) serialization.deserialize(bytes, serializer.identifier(), manifest).get();
    }

    @Test
    void aStartForAPublishedWorkflowStillHasNoInlineSpecOnTheOtherNode() {
        var start = new WorkflowCommand.Start("flow", null, Json.object().put("a", 1), null, null, Map.of(), null, "me", null);
        WorkflowCommand.Start back = roundTrip(start);
        assertThat(back.inlineSpec()).isNull();
        assertThat(back.input().path("a").asInt()).isEqualTo(1);
        assertThat(back.startedBy()).isEqualTo("me");
    }

    @Test
    void aRobotThatNeverReportedHasNoTelemetryAfterRecovery() {
        var state = new RobotEntity.State(null, null, true, null, List.of());
        RobotEntity.State back = roundTrip(state);
        assertThat(back.telemetry()).isNull();
    }

    @Test
    void aRobotResultThatWasNullStaysNull() {
        var done = new WorkflowCommand.RobotTaskFinished("s#1", 0, "r1", null, null, false);
        JsonNode result = roundTrip(done).result();
        assertThat(result).isNull();
    }

    @Test
    void aCallBetweenAgentsKeepsItsReplyTargetAndLimits() {
        CallContext cc = new CallContext(List.of("support|s1"), 3, new BigDecimal("0.25"), 1000, "support|s1/t1/c1");
        var start = new SessionCommand.StartTurn("t2", Json.object().put("request", "x"), "subj",
                new ReplyTarget.ToSession("support", "s1", "t1", "c1", "c1#a1"), Overrides.NONE, cc);
        SessionCommand.StartTurn back = roundTrip(start);
        assertThat(back.replyTo()).isEqualTo(new ReplyTarget.ToSession("support", "s1", "t1", "c1", "c1#a1"));
        assertThat(back.callContext().chain()).containsExactly("support|s1");
        assertThat(back.callContext().spendCap()).isEqualByComparingTo("0.25");

        var finished = new SessionCommand.AgentCallFinished("t1", null, "c1#a1", new TurnResult("pricing", "p", "t2",
                TurnResult.Status.CANCELLED, null, "CANCELLED", "stop", 1, 2, BigDecimal.ONE, "1", "m", BigDecimal.TEN));
        SessionCommand.AgentCallFinished fb = roundTrip(finished);
        assertThat(fb.toolCallId()).isNull();
        assertThat(fb.result().status()).isEqualTo(TurnResult.Status.CANCELLED);
        assertThat(fb.result().delegatedCost()).isEqualByComparingTo(BigDecimal.TEN);
    }

    @Test
    void policyVersionsAndAuditEntriesSurviveTheJournal() {
        var changes = java.util.List.<io.durableagents.governance.PolicyChange>of(
                new io.durableagents.governance.PolicyChange.SetAutonomy("a", io.durableagents.governance.Autonomy.FULL),
                new io.durableagents.governance.PolicyChange.SetRule("a", "refund",
                        io.durableagents.approval.ApprovalRule.above("args.amount > 5", "finance")
                                .withTimeout(java.time.Duration.ofMinutes(5), "ops")),
                new io.durableagents.governance.PolicyChange.SetBudget("a",
                        io.durableagents.agent.Budget.unlimited().perSession(100, "0.5")),
                new io.durableagents.governance.PolicyChange.SetLimits("*", Json.object().put("refund", 50)),
                new io.durableagents.governance.PolicyChange.SetRollout("a", new io.durableagents.governance.Rollout("2", 10)),
                new io.durableagents.governance.PolicyChange.SetAssignment("returns/check", java.util.List.of("person")));
        io.durableagents.governance.Policy p = io.durableagents.governance.Policy.empty();
        for (var c : changes) p = c.apply(p);
        var event = new io.durableagents.governance.internal.PolicyEntity.PolicyChanged(
                new io.durableagents.governance.PolicyVersion(1, changes, null, java.util.List.of("x"), "ada", "why",
                        java.time.Instant.parse("2026-12-19T00:00:00Z"), p.withVersion(1)));
        assertThat(roundTrip(event)).isEqualTo(event);
        var entry = new io.durableagents.governance.internal.AuditDayEntity.Recorded(new io.durableagents.governance.AuditEntry(
                "e1", java.time.Instant.parse("2026-12-19T00:00:00Z"), "ola", "PAUSE_AGENT", "agent", "a", "spike",
                Json.object().put("paused", false), null, "DONE", "a is paused"));
        assertThat(roundTrip(entry)).isEqualTo(entry);
    }

    @Test
    void theNewSessionEventsAndStateSurviveTheJournal() {
        Instant now = Instant.parse("2026-12-19T00:00:00Z");
        CallContext cc = new CallContext(List.of("a|1"), 3, null, 0, "a|1/t/c");
        var started = new SessionEvent.AgentCallStarted("t", "c", "c#a1", "ask_b", "b", "call-x", "a:1/t/c", "CALL",
                now, "ref", cc, now);
        assertThat(roundTrip(started)).isEqualTo(started);
        var handed = new SessionEvent.TurnHandedOff("t", "c", "hand_off_to_b", "b", "s", "a:1/t/c", "r", "h", 1, 2,
                BigDecimal.ONE, now);
        assertThat(roundTrip(handed)).isEqualTo(handed);
        var hook = new SessionEvent.HookApplied("t", "no-big-refunds", "1", "BEFORE_TOOL_CALL", "REPLACE", "Capped",
                "c", "before", "after", java.time.Instant.parse("2026-12-19T00:00:00Z"));
        assertThat(roundTrip(hook)).isEqualTo(hook);
        SessionState state = SessionState.empty("a", "1")
                .apply(new SessionEvent.TurnStarted("t", "1", "p", "1", "m", "in", "h", null, new ReplyTarget.None(),
                        Overrides.NONE, now, cc, List.of("refunds@1")));
        SessionState back = roundTrip(state);
        assertThat(back.turn().callContext()).isEqualTo(cc);
        assertThat(back.delegatedCost()).isEqualByComparingTo(BigDecimal.ZERO);
    }
}
