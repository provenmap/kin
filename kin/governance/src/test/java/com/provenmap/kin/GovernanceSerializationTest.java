package com.provenmap.kin;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.agent.CallContext;
import com.provenmap.kin.agent.Overrides;
import com.provenmap.kin.agent.ReplyTarget;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.agent.internal.SessionCommand;
import com.provenmap.kin.agent.internal.SessionEvent;
import com.provenmap.kin.agent.internal.SessionState;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.robot.internal.RobotEntity;
import com.provenmap.kin.workflow.internal.WorkflowCommand;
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
class GovernanceSerializationTest {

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
    void policyVersionsAndAuditEntriesSurviveTheJournal() {
        var changes = java.util.List.<com.provenmap.kin.governance.PolicyChange>of(
                new com.provenmap.kin.governance.PolicyChange.SetAutonomy("a", com.provenmap.kin.governance.Autonomy.FULL),
                new com.provenmap.kin.governance.PolicyChange.SetRule("a", "refund",
                        com.provenmap.kin.approval.ApprovalRule.above("args.amount > 5", "finance")
                                .withTimeout(java.time.Duration.ofMinutes(5), "ops")),
                new com.provenmap.kin.governance.PolicyChange.SetBudget("a",
                        com.provenmap.kin.agent.Budget.unlimited().perSession(100, "0.5")),
                new com.provenmap.kin.governance.PolicyChange.SetLimits("*", Json.object().put("refund", 50)),
                new com.provenmap.kin.governance.PolicyChange.SetRollout("a", new com.provenmap.kin.governance.Rollout("2", 10)),
                new com.provenmap.kin.governance.PolicyChange.SetAssignment("returns/check", java.util.List.of("person")));
        com.provenmap.kin.governance.Policy p = com.provenmap.kin.governance.Policy.empty();
        for (var c : changes) p = c.apply(p);
        var event = new com.provenmap.kin.governance.internal.PolicyEntity.PolicyChanged(
                new com.provenmap.kin.governance.PolicyVersion(1, changes, null, java.util.List.of("x"), "ada", "why",
                        java.time.Instant.parse("2026-12-19T00:00:00Z"), p.withVersion(1)));
        assertThat(roundTrip(event)).isEqualTo(event);
        var entry = new com.provenmap.kin.governance.internal.AuditDayEntity.Recorded(new com.provenmap.kin.governance.AuditEntry(
                "e1", java.time.Instant.parse("2026-12-19T00:00:00Z"), "ola", "PAUSE_AGENT", "agent", "a", "spike",
                Json.object().put("paused", false), null, "DONE", "a is paused"));
        assertThat(roundTrip(entry)).isEqualTo(entry);
        var scoped = new com.provenmap.kin.governance.internal.AuditDayEntity.Recorded(new com.provenmap.kin.governance.AuditEntry(
                "e2", java.time.Instant.parse("2026-12-19T00:00:00Z"), "sam", "DECIDE_TASK", "task", "t-1", "ok",
                null, null, "DONE", null, null,
                com.provenmap.kin.governance.Target.task("t-1", "finance", new java.math.BigDecimal("500.50"))));
        assertThat(roundTrip(scoped)).isEqualTo(scoped);
        // A target recorded before it could say that the amount is unknown.
        var old = (com.fasterxml.jackson.databind.node.ObjectNode) Json.toJson(scoped.entry().checked());
        old.remove("amountUnknown");
        var read = Json.fromJson(old, com.provenmap.kin.governance.Target.class);
        assertThat(read.amountUnknown()).isFalse();
        assertThat(read.amount()).isEqualByComparingTo("500.50");
    }
}
