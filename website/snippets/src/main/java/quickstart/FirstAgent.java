package quickstart;

import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.postgres.DevPostgres;
import com.provenmap.kin.tool.ToolRegistry;

import java.nio.file.Path;

public class FirstAgent {

    public static void main(String[] args) {
        String question = args.length > 0 ? String.join(" ", args) : "Where is order R-1042?";
        System.out.println(ask(Path.of("data"), 5544, question));
    }

    static String ask(Path dataDir, int port, String question) {
        // 1. A Postgres that keeps its files in dataDir. For development only.
        try (DevPostgres postgres = DevPostgres.start(dataDir, port);

             // 2. The runtime on that database, with one agent and its tools.
             Kin runtime = Kin.on(postgres)
                     .modelGateway(ScriptedModel.gateway())
                     .tools(new ToolRegistry().registerAnnotated(new OrderTools()))
                     .agent(AgentDefinition.builder("assistant", "1")
                             .systemPrompt("assistant", "1", "You help customers with their orders. Look orders up before answering.")
                             .model("scripted")
                             .tool("lookup_order")
                             .build())
                     .start()) {

            // 3. One turn in the session "customer-7".
            TurnResult turn = runtime.agents().ask("assistant", "customer-7", question).toCompletableFuture().join();
            return turn.completed() ? turn.text() : turn.failureKind() + ": " + turn.message();
        }
    }
}
