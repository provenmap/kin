package quickstart;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.postgres.DevPostgres;
import com.provenmap.kin.tool.ToolRegistry;
import com.provenmap.kin.workflow.PublishResult;
import com.provenmap.kin.workflow.StartOptions;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;

public class FirstWorkflow {

    // docs:start:classification
    public record Classification(String category, boolean refundable) {}
    // docs:end:classification

    /** {@code start <instance> <amount>}, {@code tasks}, {@code approve} or {@code status <instance>}. */
    public static void main(String[] args) throws IOException {
        System.out.println(run(Path.of("data"), 5544, args));
    }

    static String run(Path dataDir, int port, String... args) throws IOException {
        try (DevPostgres postgres = DevPostgres.start(dataDir, port);
             Kin runtime = runtime(postgres)) {
            return command(runtime, args);
        }
    }

    // docs:start:runtime
    static Kin runtime(DevPostgres postgres) {
        return Kin.on(postgres)
                .modelGateway(ScriptedModel.gateway())
                .tools(new ToolRegistry().registerAnnotated(new OrderTools()))
                .agent(AgentDefinition.builder("classifier", "1")
                        .systemPrompt("classifier", "1", "Classify the return and say whether it is refundable.")
                        .model("scripted")
                        .outputType(Classification.class)
                        .build())
                .start();
    }
    // docs:end:runtime

    // docs:start:commands
    static String command(Kin runtime, String... args) throws IOException {
        switch (args[0]) {
            case "start" -> {
                PublishResult published = join(runtime.workflows().publish(spec(), "me"));
                if (!published.published()) return "Not valid: " + published.validation().errors();
                JsonNode input = Json.object().put("orderId", "R-1042").put("reason", "It arrived broken")
                        .put("amount", Integer.parseInt(args[2]));
                join(runtime.workflows().start("refund-request", args[1], input, StartOptions.defaults()));
                awaitQuiet(runtime, args[1]);
                return status(runtime, args[1]);
            }
            case "approve" -> {
                List<PendingTask> open = join(runtime.tasks().pending("finance"));
                for (PendingTask t : open) {
                    join(runtime.tasks().decide(t.task().taskId(), Decision.approve("maria")));
                }
                return "Approved " + open.size();
            }
            case "status" -> {
                awaitQuiet(runtime, args[1]);
                return status(runtime, args[1]);
            }
            default -> throw new IllegalArgumentException("Unknown command " + args[0]);
        }
    }

    static String status(Kin runtime, String instanceId) {
        var details = join(runtime.workflows().details(instanceId));
        String at = details.status().active().stream().map(p -> p.nodeId()).toList().toString();
        return details.status().finished() ? details.status().status() + " " + details.result()
                : details.status().status() + " at " + at;
    }
    // docs:end:commands

    /** Waits until the instance finishes or stops at the review. */
    static void awaitQuiet(Kin runtime, String instanceId) {
        for (int i = 0; i < 150; i++) {
            var s = join(runtime.workflows().status(instanceId));
            if (s.finished() || s.active().stream().anyMatch(p -> p.nodeId().equals("review"))) return;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    static JsonNode spec() throws IOException {
        try (InputStream in = FirstWorkflow.class.getResourceAsStream("/refund-request.json")) {
            return Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    static <T> T join(CompletionStage<T> stage) {
        return stage.toCompletableFuture().orTimeout(Duration.ofSeconds(30).toSeconds(), java.util.concurrent.TimeUnit.SECONDS).join();
    }
}
