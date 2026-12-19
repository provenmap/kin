package io.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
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
}
