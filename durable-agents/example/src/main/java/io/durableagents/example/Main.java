package io.durableagents.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import io.durableagents.DurableAgents;
import io.durableagents.agent.AgentDefinition;
import io.durableagents.agent.Budget;
import io.durableagents.agent.RetryPolicy;
import io.durableagents.approval.ApprovalPolicy;
import io.durableagents.approval.ApprovalRule;
import io.durableagents.json.Json;
import io.durableagents.langchain4j.LangChain4jModelGateway;
import io.durableagents.langchain4j.Models;
import io.durableagents.mcp.McpAuthorizer;
import io.durableagents.mcp.McpClient;
import io.durableagents.mcp.McpHttpEndpoint;
import io.durableagents.mcp.McpPrincipal;
import io.durableagents.mcp.McpServer;
import io.durableagents.mcp.McpTools;
import io.durableagents.mcp.HttpMcpTransport;
import io.durableagents.model.ModelGateway;
import io.durableagents.model.PriceTable;
import io.durableagents.model.RoutingModelGateway;
import io.durableagents.postgres.DurableAgentsSchema;
import io.durableagents.postgres.DevPostgres;
import io.durableagents.postgres.PostgresPayloadStore;
import io.durableagents.tool.ToolRegistry;
import io.durableagents.viewer.DemoNode;
import io.durableagents.viewer.DevViewer;
import io.durableagents.workflow.PublishResult;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.javadsl.AskPattern;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.receptionist.Receptionist;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The Durable Agents example: a returns desk.
 *
 * <ul>
 *   <li>Two agents: {@code returns-classifier} (structured output; chooses its own checks with read-only tools) and {@code returns-assistant} (tools, approval above a limit)</li>
 *   <li>One workflow, {@code return-request}: agent step, decision, human review, tool with compensation, parallel
 *       branches, an MCP tool, an external carrier, an event and a timer</li>
 *   <li>MCP: the warehouse's tools are served from an MCP endpoint and used through the MCP client</li>
 *   <li>Postgres: an embedded server, started by the example, holds the journal and the payloads</li>
 *   <li>The dev viewer at http://127.0.0.1:8090/</li>
 * </ul>
 *
 * Run {@code ./run-example.sh} for one node, or {@code ./run-example.sh --cluster 3} for three nodes with the
 * "stop node" button in the viewer.
 */
public final class Main {

    static final String SYSTEM_NAME = "durable-agents-example";

    record Options(int nodes, int viewerPort, int mcpPort, int seedPort, Duration rate, boolean traffic,
                   boolean autoReview, boolean worker, int index, int dbPort, long parentPid, boolean demo) {}

    public static void main(String[] args) throws Exception {
        Options o = parse(args);
        System.setProperty("node", "node-" + o.index());
        if (o.worker()) runWorker(o);
        else runMain(o);
    }

    static Options parse(String[] args) {
        int nodes = 1, viewerPort = 8090, mcpPort = 8091, seedPort = 0, index = 1, dbPort = 0;
        long parentPid = 0;
        Duration rate = Duration.ofSeconds(6);
        boolean traffic = true, autoReview = true, worker = false, demo = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--cluster" -> nodes = Integer.parseInt(args[++i]);
                case "--viewer-port" -> viewerPort = Integer.parseInt(args[++i]);
                case "--mcp-port" -> mcpPort = Integer.parseInt(args[++i]);
                case "--seed-port" -> seedPort = Integer.parseInt(args[++i]);
                case "--rate" -> rate = Duration.ofMillis((long) (Double.parseDouble(args[++i]) * 1000));
                case "--no-traffic" -> traffic = false;
                case "--no-auto-review" -> autoReview = false;
                case "--demo" -> demo = true;
                case "--worker" -> worker = true;
                case "--index" -> index = Integer.parseInt(args[++i]);
                case "--db-port" -> dbPort = Integer.parseInt(args[++i]);
                case "--parent-pid" -> parentPid = Long.parseLong(args[++i]);
                case "--help", "-h" -> {
                    System.out.println("""
                            Usage: run-example.sh [--cluster N] [--rate SECONDS] [--no-traffic] [--no-auto-review] [--demo]
                                                  [--viewer-port 8090] [--mcp-port 8091]
                              --cluster N        run N nodes (this one and N-1 worker JVMs); turns on demo mode
                              --rate SECONDS     start a return request this often (default 6)
                              --no-traffic       start nothing; drive it yourself
                              --no-auto-review   leave human tasks open
                              --demo             show the "stop node" button even with one node
                            Model: DURABLE_AGENTS_MODEL=ollama:llama3.2 or openai:gpt-4o-mini (needs OPENAI_API_KEY);
                                   without it the example uses a built-in demo model.""");
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown option " + args[i] + "; try --help");
            }
        }
        return new Options(nodes, viewerPort, mcpPort, seedPort, rate, traffic, autoReview, worker, index, dbPort,
                parentPid, demo || nodes > 1);
    }

    // ------------------------------------------------------------------------------------------------
    // The first node: database, MCP server, viewer, traffic, and the worker processes
    // ------------------------------------------------------------------------------------------------

    static void runMain(Options o) throws Exception {
        Logger log = LoggerFactory.getLogger(Main.class);
        log.info("Starting the embedded Postgres");
        DevPostgres pg = DevPostgres.startTemporary();
        int seedPort = o.seedPort() > 0 ? o.seedPort() : freePort();
        String mcpToken = UUID.randomUUID().toString(); // Shared with worker nodes through their environment only.

        ActorSystem<Void> system = ActorSystem.create(Behaviors.empty(), SYSTEM_NAME,
                nodeConfig(seedPort, seedPort, pg.config()));
        List<Process> workers = new ArrayList<>();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Process p : workers) p.destroy();
            for (Process p : workers) {
                try {
                    p.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                p.destroyForcibly();
            }
            system.terminate();
            try {
                system.getWhenTerminated().toCompletableFuture().get(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Shutting down anyway.
            }
            pg.close();
        }, "example-shutdown"));

        DurableAgentsSchema.create(PostgresPayloadStore.forSystem(system).connectionFactory()).toCompletableFuture().get(30, TimeUnit.SECONDS);
        awaitUp(system);

        // The warehouse's MCP server. In real life this is another service; here it shares the JVM.
        ToolRegistry warehouse = new ToolRegistry().registerAnnotated(new WarehouseTools());
        McpServer mcp = new McpServer(warehouse, List.of("stock_level", "create_return_label"), "demo-warehouse", "1");
        McpAuthorizer auth = token -> mcpToken.equals(token)
                ? Optional.of(new McpPrincipal("durable-agents-example", Set.of())) : Optional.empty();
        new McpHttpEndpoint(mcp, auth).bind(system, "127.0.0.1", o.mcpPort()).toCompletableFuture().get(10, TimeUnit.SECONDS);

        // Workers first, so every node runs sharding before the first entity is used.
        for (int i = 2; i <= o.nodes(); i++) workers.add(startWorker(i, seedPort, pg.port(), o.mcpPort(), mcpToken));
        AtomicReference<DurableAgents> ref = new AtomicReference<>();
        DurableAgents runtime = buildLayer(system, o.mcpPort(), mcpToken, ref);
        if (o.nodes() > 1) waitForWorkers(system, o.nodes() - 1, Duration.ofSeconds(120), log);

        PublishResult published = runtime.workflows().publish(readSpec(), "example").toCompletableFuture().get(10, TimeUnit.SECONDS);
        if (!published.published()) throw new IllegalStateException("The example workflow is not valid: " + published.validation());
        log.info("Published workflow return-request v{} ({})", published.version(), published.validation());

        DevViewer.start(runtime, new DevViewer.Options("127.0.0.1", o.viewerPort(), o.demo(), "Returns desk"))
                .toCompletableFuture().get(10, TimeUnit.SECONDS);


        Traffic traffic = new Traffic(runtime);
        if (o.autoReview()) traffic.startReviewer(Duration.ofSeconds(6));
        if (o.traffic()) traffic.startReturns(o.rate());

        String model = modelName();
        System.out.println();
        System.out.println("  Durable Agents example is running" + (o.nodes() > 1 ? " on " + o.nodes() + " nodes" : "") + ".");
        System.out.println("  Dev viewer:   http://127.0.0.1:" + o.viewerPort() + "/");
        System.out.println("  MCP endpoint: http://127.0.0.1:" + o.mcpPort() + "/mcp (warehouse tools; bearer token required)");
        System.out.println("  Postgres:     localhost:" + pg.port() + " (embedded, removed on exit)");
        System.out.println("  Model:        " + model + (model.startsWith("demo") ? " (built in; set DURABLE_AGENTS_MODEL to use a real one)" : ""));
        if (o.demo()) System.out.println("  Demo mode:    the Cluster tab can stop a worker node mid-workflow.");
        System.out.println("  Press Ctrl+C to stop.");
        System.out.println();
        Thread.currentThread().join();
    }

    // ------------------------------------------------------------------------------------------------
    // Worker nodes
    // ------------------------------------------------------------------------------------------------

    static Process startWorker(int index, int seedPort, int dbPort, int mcpPort, String mcpToken) throws IOException {
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> cmd = new ArrayList<>(List.of(java, "-Xmx384m", "-Dnode=node-" + index, "-cp",
                System.getProperty("java.class.path"), Main.class.getName(), "--worker", "--index", String.valueOf(index),
                "--seed-port", String.valueOf(seedPort), "--db-port", String.valueOf(dbPort),
                "--mcp-port", String.valueOf(mcpPort), "--parent-pid", String.valueOf(ProcessHandle.current().pid())));
        ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
        pb.environment().put("DURABLE_AGENTS_EXAMPLE_MCP_TOKEN", mcpToken);
        return pb.start();
    }

    static void runWorker(Options o) throws Exception {
        Logger log = LoggerFactory.getLogger(Main.class);
        if (o.parentPid() > 0) {
            ProcessHandle.of(o.parentPid()).ifPresent(p -> p.onExit().thenRun(() -> Runtime.getRuntime().halt(0)));
        }
        Config db = io.durableagents.postgres.PostgresConfig.forDatabase("localhost", o.dbPort(), "postgres", "postgres", "postgres");
        ActorSystem<Void> system = ActorSystem.create(Behaviors.empty(), SYSTEM_NAME, nodeConfig(0, o.seedPort(), db));
        awaitUp(system);
        String token = System.getenv("DURABLE_AGENTS_EXAMPLE_MCP_TOKEN");
        buildLayer(system, o.mcpPort(), token, new AtomicReference<>());
        // Registered last: the first node waits for it, so it knows this node's sharding has started.
        DemoNode.install(system, true);
        log.info("Worker node {} joined the cluster", o.index());
        Thread.currentThread().join();
    }

    // ------------------------------------------------------------------------------------------------
    // What every node runs
    // ------------------------------------------------------------------------------------------------

    static DurableAgents buildLayer(ActorSystem<?> system, int mcpPort, String mcpToken, AtomicReference<DurableAgents> ref)
            throws Exception {
        ToolRegistry tools = new ToolRegistry().registerAnnotated(new ReturnsTools());
        McpClient warehouse = new McpClient(new HttpMcpTransport(URI.create("http://127.0.0.1:" + mcpPort + "/mcp"),
                () -> mcpToken, Duration.ofSeconds(30)));
        warehouse.connect().toCompletableFuture().get(20, TimeUnit.SECONDS);
        McpTools.registerAll(tools, warehouse, "warehouse_").toCompletableFuture().get(20, TimeUnit.SECONDS);

        String model = modelName();
        DurableAgents runtime = DurableAgents.builder(system)
                .modelGateway(modelGateway())
                // Demo prices for the built-in model, so the timeline shows costs. Real models: set your provider's prices.
                .prices(PriceTable.free().price("demo", "0.15", "0.60").price("demo-v2", "0.10", "0.40"))
                .payloadStore(PostgresPayloadStore.forSystem(system))
                .tools(tools)
                .approvalPolicy(new ApprovalPolicy() {
                    @Override
                    public JsonNode limits(String agentType) {
                        return Json.object().put("refundLimit", 50);
                    }
                })
                .agent(AgentDefinition.builder("returns-classifier", "2")
                        .prompt("returns-classifier", "2", """
                                You classify product return requests for an online store.
                                Read the order id, the customer's reason and the amount, then check what you need \
                                before deciding: the order, the carrier's tracking record, the customer's recent \
                                returns, or whether a replacement is in stock. Skip checks a low-value claim does not need.
                                Answer with only a JSON object: {"category": one of "damaged", "wrong_item", \
                                "late_delivery", "changed_mind"; "refundable": true or false; "reason": one short sentence}.
                                Changed-mind returns are refundable only up to 30, and not for customers with 4 or \
                                more returns in 90 days. Late deliveries are refundable only if the carrier shows them late.""")
                        .model(model)
                        .tool("lookup_order")
                        .tool("carrier_tracking")
                        .tool("return_history")
                        .tool("warehouse_stock_level")
                        .outputType(Classification.class)
                        .modelRetries(new RetryPolicy(3, Duration.ofSeconds(1), Duration.ofSeconds(8)))
                        .build())
                .agent(AgentDefinition.builder("returns-assistant", "1")
                        .prompt("returns-assistant", "1", """
                                You are the returns assistant of an online store. Be brief and friendly.
                                Look orders up before answering. Check stock with the warehouse tool when asked about \
                                replacements. Refund only when the customer asks for it and the order was delivered.""")
                        .model(model)
                        .tool("lookup_order")
                        .tool("warehouse_stock_level")
                        .tool("issue_refund", ApprovalRule.above("args.amount > limits.refundLimit", "finance"))
                        .budget(Budget.unlimited().perSession(20_000, null))
                        .build())
                .externalTasks("carrier", new Carrier(ref))
                .start();
        ref.set(runtime);
        return runtime;
    }

    /** The classifier's answer. */
    public record Classification(String category, boolean refundable, String reason) {}

    static String modelName() {
        String m = System.getenv("DURABLE_AGENTS_MODEL");
        return m == null || m.isBlank() ? "demo" : m.strip();
    }

    static ModelGateway modelGateway() {
        String ollama = Optional.ofNullable(System.getenv("OLLAMA_URL")).orElse("http://localhost:11434");
        LangChain4jModelGateway real = LangChain4jModelGateway.builder()
                .resolver(Models.byPrefix(ollama, System.getenv("OPENAI_API_KEY")))
                .build();
        DemoModelGateway demo = new DemoModelGateway();
        return new RoutingModelGateway().route("demo", demo).route("ollama:", real).route("openai:", real);
    }

    static JsonNode readSpec() throws IOException {
        try (InputStream in = Main.class.getResourceAsStream("/io/durableagents/example/return-request.json")) {
            return Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    static Config nodeConfig(int port, int seedPort, Config db) {
        Map<String, Object> m = new HashMap<>();
        m.put("pekko.remote.artery.canonical.port", port);
        m.put("pekko.cluster.seed-nodes", List.of("pekko://" + SYSTEM_NAME + "@127.0.0.1:" + seedPort));
        return ConfigFactory.parseMap(m).withFallback(db).withFallback(ConfigFactory.parseString("""
                pekko.actor.provider = cluster
                pekko.remote.artery.canonical.hostname = 127.0.0.1
                pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
                pekko.cluster.split-brain-resolver.active-strategy = keep-majority
                pekko.cluster.split-brain-resolver.stable-after = 5s
                pekko.cluster.sharding.distributed-data.durable.keys = []
                # The default (majority + 3) needs every node of a 3-node cluster, so the coordinator would stall
                # until a stopped node is downed. A plain majority keeps it working through the demo's node stop.
                pekko.cluster.sharding.coordinator-state.write-majority-plus = 0
                pekko.cluster.sharding.coordinator-state.read-majority-plus = 0
                pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                pekko.loggers = ["org.apache.pekko.event.slf4j.Slf4jLogger"]
                pekko.logging-filter = "org.apache.pekko.event.slf4j.Slf4jLoggingFilter"
                pekko.loglevel = INFO
                pekko.coordinated-shutdown.run-by-jvm-shutdown-hook = off
                durable-agents.session-idle-timeout = 5 minutes
                """)).withFallback(ConfigFactory.load()).resolve();
    }

    static void awaitUp(ActorSystem<?> system) throws InterruptedException {
        Cluster cluster = Cluster.get(system);
        long deadline = System.currentTimeMillis() + 60_000;
        while (cluster.selfMember().status() != MemberStatus.up()) {
            if (System.currentTimeMillis() > deadline) throw new IllegalStateException("The node did not join the cluster");
            Thread.sleep(100);
        }
    }

    /** Waits until {@code n} workers have started their runtime; each registers its demo agent when it has. */
    static void waitForWorkers(ActorSystem<?> system, int n, Duration max, Logger log) throws Exception {
        long deadline = System.currentTimeMillis() + max.toMillis();
        while (System.currentTimeMillis() < deadline) {
            Receptionist.Listing listing = AskPattern.<Receptionist.Command, Receptionist.Listing>ask(system.receptionist(),
                    r -> Receptionist.find(DemoNode.KEY, r), Duration.ofSeconds(3), system.scheduler())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            if (listing.getServiceInstances(DemoNode.KEY).size() >= n) {
                log.info("All {} nodes are up and running Durable Agents", n + 1);
                return;
            }
            Thread.sleep(250);
        }
        log.warn("Only some worker nodes started within {}; carrying on", max);
    }

    static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
