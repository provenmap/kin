package com.provenmap.kin;

import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.extension.RuntimeExtension;
import com.provenmap.kin.extension.RuntimeOverrides;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.trigger.Trigger;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

/** A node starts no session, workflow or trigger before its extensions have loaded their settings. */
class HeldUntilReadyTest {

    @Test
    void workThatArrivesBeforeTheSettingsAreLoadedWaitsForThem() throws Exception {
        CompletableFuture<Void> loaded = new CompletableFuture<>();
        RuntimeExtension slow = new RuntimeExtension() {
            @Override
            public RuntimeOverrides overrides() {
                return new RuntimeOverrides() {
                    @Override
                    public CompletionStage<Void> ready() {
                        return loaded;
                    }

                    @Override
                    public boolean triggerPaused(String trigger) {
                        return loaded.isDone() && trigger.equals("paused");
                    }
                };
            }
        };
        AtomicInteger calls = new AtomicInteger();
        ActorTestKit kit = TestSupport.testKit();
        try {
            Kin runtime = Kin.builder(kit.system()).extension(slow)
                    .modelGateway(new ScriptedModelGateway(r -> {
                        calls.incrementAndGet();
                        return reply(r, "hello");
                    }))
                    .agent(AgentDefinition.builder("greeter", "1").systemPrompt("g", "1", "Greet.").model("m").build())
                    .trigger(Trigger.onEvent("ping").named("open").startWorkflow("greet").instanceId("'open-' & key").build())
                    .trigger(Trigger.onEvent("ping").named("paused").startWorkflow("greet").instanceId("'paused-' & key").build())
                    .start();
            await(runtime.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"greet","start":"a","nodes":[
                      {"id":"a","type":"agent","agent":"greeter","input":"'go'","next":"done"},
                      {"id":"done","type":"end"}]}"""), "test"));

            CompletionStage<TurnResult> turn = runtime.agents().ask("greeter", "s-1", "hi");
            CompletionStage<Integer> started = runtime.workflows().start("greet", "w-1", Json.object(), StartOptions.defaults());
            runtime.workflows().publishEvent("ping", "k", Json.object());
            Thread.sleep(700);
            assertThat(calls).hasValue(0);
            assertThat(turn.toCompletableFuture()).isNotDone();
            assertThat(started.toCompletableFuture()).isNotDone();

            loaded.complete(null);
            assertThat(await(turn).text()).isEqualTo("hello");
            await(started);
            for (String id : new String[] {"w-1", "open-k"}) {
                waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().status(id)).status() == WorkflowStatus.Status.COMPLETED);
            }
            // The pause, known only once the settings were there, holds for the event that came before.
            assertThat(await(runtime.workflows().status("paused-k")).status()).isEqualTo(WorkflowStatus.Status.NOT_STARTED);
        } finally {
            kit.shutdownTestKit();
        }
    }
}
