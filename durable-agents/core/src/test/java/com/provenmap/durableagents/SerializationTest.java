package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.CallContext;
import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.agent.ReplyTarget;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.agent.internal.SessionCommand;
import com.provenmap.durableagents.agent.internal.SessionEvent;
import com.provenmap.durableagents.agent.internal.SessionState;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.robot.internal.RobotEntity;
import com.provenmap.durableagents.workflow.internal.WorkflowCommand;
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
