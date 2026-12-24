package guides;

import com.typesafe.config.ConfigFactory;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.console.Console;
import com.provenmap.durableagents.console.ConsoleAuth;
import com.provenmap.durableagents.console.ConsoleAuth.DevUser;
import com.provenmap.durableagents.console.OidcAuth;
import com.provenmap.durableagents.governance.AuditQuery;
import com.provenmap.durableagents.governance.Autonomy;
import com.provenmap.durableagents.governance.ConsoleRole;
import com.provenmap.durableagents.governance.Governance;
import com.provenmap.durableagents.governance.PolicyChange;
import com.provenmap.durableagents.governance.Principal;
import com.provenmap.durableagents.governance.RoleGrant;
import com.provenmap.durableagents.governance.Rollout;
import com.provenmap.durableagents.governance.Scope;
import com.provenmap.durableagents.grpc.GrpcToolSource;
import com.provenmap.durableagents.langchain4j.LangChain4jModelGateway;
import com.provenmap.durableagents.langchain4j.Models;
import com.provenmap.durableagents.mcp.HttpMcpTransport;
import com.provenmap.durableagents.mcp.McpAuthorizer;
import com.provenmap.durableagents.mcp.McpClient;
import com.provenmap.durableagents.mcp.McpHttpEndpoint;
import com.provenmap.durableagents.mcp.McpPrincipal;
import com.provenmap.durableagents.mcp.McpServer;
import com.provenmap.durableagents.mcp.McpTools;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.PriceTable;
import com.provenmap.durableagents.postgres.DurableAgentsSchema;
import com.provenmap.durableagents.postgres.PostgresConfig;
import com.provenmap.durableagents.postgres.PostgresPayloadStore;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.viewer.DevViewer;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.javadsl.Behaviors;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Snippets that need an outside system, so they are compiled and not run. */
final class Setups {

    static ModelGateway models() {
        // docs:start:models
        ModelGateway models = LangChain4jModelGateway.builder()
                .streaming("ollama:llama3.2", Models.ollama("http://localhost:11434", "llama3.2"))
                .streaming("openai:gpt-4o-mini", Models.openAi(System.getenv("OPENAI_API_KEY"), "gpt-4o-mini"))
                .streaming("local", Models.openAiCompatible("http://localhost:8000/v1", "none", "my-model"))
                .build();
        // docs:end:models
        return models;
    }

    static ModelGateway resolver() {
        // docs:start:model-resolver
        ModelGateway models = LangChain4jModelGateway.builder()
                .resolver(Models.byPrefix("http://localhost:11434", System.getenv("OPENAI_API_KEY")))
                .build();
        // docs:end:model-resolver
        return models;
    }

    static PriceTable prices() {
        // docs:start:prices
        PriceTable prices = PriceTable.free()
                .price("openai:gpt-4o-mini", "0.15", "0.60");   // per million input and output tokens
        // docs:end:prices
        return prices;
    }

    static void postgres(ModelGateway models) {
        // docs:start:postgres
        ActorSystem<Void> system = ActorSystem.create(Behaviors.empty(), "shop",
                PostgresConfig.fromEnvironment().withFallback(ConfigFactory.load()));

        PostgresPayloadStore payloads = PostgresPayloadStore.forSystem(system);
        DurableAgentsSchema.create(payloads.connectionFactory()).toCompletableFuture().join();

        DurableAgents runtime = DurableAgents.builder(system)
                .modelGateway(models)
                .payloadStore(payloads)
                .start();
        // docs:end:postgres
    }

    static void mcpClient(ToolRegistry tools) {
        // docs:start:mcp-client
        McpClient warehouse = new McpClient(new HttpMcpTransport(
                URI.create("https://warehouse.example.com/mcp"),
                () -> System.getenv("WAREHOUSE_MCP_TOKEN"),
                Duration.ofSeconds(30)));
        warehouse.connect().toCompletableFuture().join();
        McpTools.registerAll(tools, warehouse, "warehouse_").toCompletableFuture().join();
        // docs:end:mcp-client
    }

    static void mcpServer(ActorSystem<?> system, ToolRegistry tools, java.util.function.Predicate<String> valid) {
        // docs:start:mcp-server
        McpServer server = new McpServer(tools, List.of("lookup_order", "issue_refund"), "shop", "1");
        McpAuthorizer authorizer = token -> valid.test(token)
                ? Optional.of(new McpPrincipal("partner", Set.of("refunds")))
                : Optional.empty();
        new McpHttpEndpoint(server, authorizer).bind(system, "127.0.0.1", 8091);   // serves /mcp
        // docs:end:mcp-server
    }

    static void grpc(ToolRegistry tools) {
        // docs:start:grpc-client
        GrpcToolSource pricing = GrpcToolSource.plaintext("localhost", 50051);
        pricing.registerAll(tools, "pricing_").toCompletableFuture().join();
        // docs:end:grpc-client
    }

    static void viewer(DurableAgents runtime) {
        // docs:start:viewer
        DevViewer.start(runtime, DevViewer.Options.local(8090));
        // docs:end:viewer
    }

    static void governance(ActorSystem<?> system, ModelGateway models) {
        // docs:start:governance
        DurableAgents runtime = DurableAgents.builder(system)
                .extension(Governance.extension())
                .modelGateway(models)
                .start();
        Governance governance = Governance.of(runtime);
        // docs:end:governance

        // docs:start:controls
        Principal ola = Principal.of("ola", RoleGrant.of(ConsoleRole.OPERATOR));
        governance.pauseAgent(ola, "returns-assistant", "refund spike");

        Principal pia = Principal.of("pia", RoleGrant.of(ConsoleRole.POLICY_ADMIN));
        governance.changePolicy(pia, List.of(
                new PolicyChange.SetAutonomy("returns-assistant", Autonomy.APPROVE),
                new PolicyChange.SetRollout("returns-classifier", new Rollout("3", 10))),
                -1, "New prompt: ask first, and try version 3 on 10% of sessions");

        Principal ana = Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN));
        governance.audit(ana, AuditQuery.lastDays(7).by("ola"));
        // docs:end:controls
    }

    static void devConsole(DurableAgents runtime) {
        // docs:start:console-dev
        Console.builder(runtime, ConsoleAuth.devUsers(
                        DevUser.of("ana", "dev", RoleGrant.of(ConsoleRole.ADMIN)),
                        DevUser.of("finn", "dev", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("finance").upTo("500")))))
                .options(Console.Options.local(8092))
                .start();
        // docs:end:console-dev
    }

    static void console(DurableAgents runtime, byte[] signingKey) {
        // docs:start:console-oidc
        ConsoleAuth auth = OidcAuth.builder("https://login.example.com", "console")
                .clientSecret(System.getenv("CONSOLE_OIDC_SECRET"))
                .principal(claims -> claims.path("groups").toString().contains("ops")
                        ? Optional.of(new Principal(claims.path("sub").asText(), claims.path("name").asText(),
                                List.of(RoleGrant.of(ConsoleRole.OPERATOR))))
                        : Optional.empty())
                .build();

        Console.builder(runtime, auth)
                .options(Console.Options.local(8092)
                        .withHost("0.0.0.0")
                        .withPublicUrl("https://console.example.com")
                        .withSecureCookies(true)
                        .withSigningKey(signingKey))   // at least 32 bytes, the same on every node
                .start();
        // docs:end:console-oidc
    }

    private Setups() {}
}
