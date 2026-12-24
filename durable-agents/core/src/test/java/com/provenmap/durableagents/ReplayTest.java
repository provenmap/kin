package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.replay.ReplayOptions;
import com.provenmap.durableagents.replay.ReplayReport;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.workflow.StartOptions;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.model.ScriptedModelGateway.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Replay never calls real tools and never writes business events; it only compares. */
class ReplayTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static final Tools tools = new Tools();

    public static class Tools {
        final AtomicInteger stockCalls = new AtomicInteger();

        @AgentTool(description = "Stock level for a SKU", readOnly = true)
        public Map<String, Object> stockLevel(String sku) {
            stockCalls.incrementAndGet();
            return Map.of("sku", sku, "onHand", 3);
        }
    }

    /** The recorded model: looks up stock, then answers. */
    static final ModelGateway recorded = new ScriptedModelGateway(r -> hasToolResult(r, "stock_level")
            ? reply(r, "We have 3 in stock.")
            : callTool(r, "", "stock_level", Map.of("sku", "S-1")));

    /** A candidate model that answers the same way. */
    static final ModelGateway same = recorded;

    /** A candidate model that words the answer differently. */
    static final ModelGateway reworded = new ScriptedModelGateway(r -> hasToolResult(r, "stock_level")
            ? reply(r, "Three units are available.")
            : callTool(r, "", "stock_level", Map.of("sku", "S-1")));

    /** A candidate model that looks up a different SKU: the run diverges at the tool call. */
    static final ModelGateway divergent = new ScriptedModelGateway(r -> hasToolResult(r, "stock_level")
            ? reply(r, "Done")
            : callTool(r, "", "stock_level", Map.of("sku", "S-2")));

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        runtime = DurableAgents.builder(kit.system())
                .modelGateway(recorded)
                .tools(new ToolRegistry().registerAnnotated(tools))
                .agent(AgentDefinition.builder("stock", "1").prompt("stock", "1", "Answer stock questions.")
                        .model("m1").tool("stock_level").build())
                .start();
        await(runtime.agents().ask("stock", "r1", "Do you have S-1?"));
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    @Test
    void stepReplayWithTheSameModelMatches() {
        int before = tools.stockCalls.get();
        ReplayReport r = await(runtime.replay().stepReplay("stock", "r1", ReplayOptions.sameModel().via(same)));
        assertThat(r.compared()).isEqualTo(2);
        assertThat(r.allMatch()).as(String.valueOf(r)).isTrue();
        assertThat(tools.stockCalls.get()).isEqualTo(before);
        assertThat(runtime.replay().report(r.id())).isPresent();
    }

    @Test
    void stepReplayShowsADifferentAnswer() {
        ReplayReport r = await(runtime.replay().stepReplay("stock", "r1", ReplayOptions.model("m2").via(reworded)));
        assertThat(r.allMatch()).isFalse();
        assertThat(r.steps()).anyMatch(s -> !s.match() && s.replayed().toString().contains("Three units"));
        assertThat(r.model()).isEqualTo("m2");
    }

    @Test
    void runReplayUsesRecordedToolResultsAndReportsDivergence() {
        int before = tools.stockCalls.get();
        ReplayReport ok = await(runtime.replay().runReplay("stock", "r1", ReplayOptions.sameModel().via(same)));
        assertThat(ok.diverged()).as(String.valueOf(ok)).isFalse();
        ReplayReport bad = await(runtime.replay().runReplay("stock", "r1", ReplayOptions.model("m3").via(divergent)));
        assertThat(bad.diverged()).isTrue();
        assertThat(bad.divergence()).contains("stock_level");
        assertThat(tools.stockCalls.get()).isEqualTo(before);
    }

    @Test
    void replayDoesNotWriteToTheSession() {
        long before = await(new com.provenmap.durableagents.replay.JournalReader(kit.system())
                .events(com.provenmap.durableagents.replay.Replay.PersistenceIds.session("stock", "r1"))).size();
        await(runtime.replay().runReplay("stock", "r1", ReplayOptions.sameModel().via(same)));
        long after = await(new com.provenmap.durableagents.replay.JournalReader(kit.system())
                .events(com.provenmap.durableagents.replay.Replay.PersistenceIds.session("stock", "r1"))).size();
        assertThat(after).isEqualTo(before);
    }

    @Test
    void expressionsInJsonata() {
        var e = runtime.services().expressions;
        JsonNode ctx = Json.parse("{\"args\":{\"amount\":120},\"limits\":{\"refundLimit\":50},\"items\":[{\"p\":2},{\"p\":3}]}");
        assertThat(e.evaluateBoolean("args.amount > limits.refundLimit", ctx)).isTrue();
        assertThat(e.evaluate("$sum(items.p)", ctx).asInt()).isEqualTo(5);
        assertThat(e.evaluate("nothing.here", ctx).isMissingNode()).isTrue();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> e.check("args.amount >"))
                .isInstanceOf(com.provenmap.durableagents.expr.ExpressionException.class);
    }

    @Test
    void workflowAnswersCanBeComparedToo() {
        await(runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"ask-stock","start":"a","nodes":[
                  {"id":"a","type":"agent","agent":"stock","session":"step","input":"'Do you have S-1?'","next":"e"},
                  {"id":"e","type":"end","result":"state.a"}]}"""), "test"));
        await(runtime.workflows().start("ask-stock", "as-1", Json.object(), StartOptions.defaults()));
        await(runtime.workflows().awaitResult("as-1", Duration.ofSeconds(5)));
        ReplayReport r = await(runtime.replay().runReplayWorkflow("as-1", ReplayOptions.model("m2").via(reworded)));
        assertThat(r.steps()).isNotEmpty();
        assertThat(r.allMatch()).isFalse();
    }
}
