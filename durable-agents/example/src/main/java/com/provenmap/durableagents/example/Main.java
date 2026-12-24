package com.provenmap.durableagents.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.AgentCall;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.agent.RetryPolicy;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.hook.HookDecision;
import com.provenmap.durableagents.hook.Hooks;
import com.provenmap.durableagents.skill.AgentProfile;
import com.provenmap.durableagents.skill.Skill;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.langchain4j.LangChain4jModelGateway;
import com.provenmap.durableagents.langchain4j.Models;
import com.provenmap.durableagents.mcp.McpAuthorizer;
import com.provenmap.durableagents.mcp.McpClient;
import com.provenmap.durableagents.mcp.McpHttpEndpoint;
import com.provenmap.durableagents.mcp.McpPrincipal;
import com.provenmap.durableagents.mcp.McpServer;
import com.provenmap.durableagents.mcp.McpTools;
import com.provenmap.durableagents.mcp.HttpMcpTransport;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.PriceTable;
import com.provenmap.durableagents.model.RoutingModelGateway;
import com.provenmap.durableagents.participant.AssignmentPolicy;
import com.provenmap.durableagents.participant.Capability;
import com.provenmap.durableagents.participant.Person;
import com.provenmap.durableagents.participant.StaticPersonDirectory;
import com.provenmap.durableagents.robot.RobotInfo;
import com.provenmap.durableagents.robot.SimulatedFleet;
import com.provenmap.durableagents.trigger.Trigger;
import com.provenmap.durableagents.postgres.DurableAgentsSchema;
import com.provenmap.durableagents.postgres.DevPostgres;
import com.provenmap.durableagents.postgres.PostgresPayloadStore;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.viewer.DemoNode;
import com.provenmap.durableagents.console.Console;
import com.provenmap.durableagents.console.ConsoleAuth;
import com.provenmap.durableagents.console.ConsoleAuth.DevUser;
import com.provenmap.durableagents.governance.ConsoleRole;
import com.provenmap.durableagents.governance.Governance;
import com.provenmap.durableagents.governance.RoleGrant;
import com.provenmap.durableagents.governance.Scope;
import com.provenmap.durableagents.viewer.DevViewer;
import com.provenmap.durableagents.workflow.PublishResult;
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
 *   <li>Four agents: {@code returns-classifier} (structured output; chooses its own checks with read-only tools),
 *       {@code returns-assistant} (tools, approval above a limit), {@code returns-planner} (writes the plan for a
 *       wrong item) and {@code refund-approver} (takes the desk's review when {@code --autonomy} allows it)</li>
 *   <li>Workflow {@code return-request}: agent step, decision, a task node given to a person on the returns desk,
 *       a plan node, tool with compensation, parallel branches, an MCP tool, an external carrier, an event, a task
 *       node given to a robot, and a timer</li>
 *   <li>Workflow {@code stock-check}, started every two minutes by a schedule trigger; {@code return-request} is also
 *       started by a {@code return-requested} event trigger</li>
 *   <li>Participants: three demo people (a static person directory), the agents' capabilities, and five simulated
 *       shelving robots</li>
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
                   boolean autoReview, boolean worker, int index, int dbPort, long parentPid, boolean demo,
                   boolean autonomy, int consolePort, boolean manual) {}

    public static void main(String[] args) throws Exception {
        Options o = parse(args);
        System.setProperty("node", "node-" + o.index());
        if (o.worker()) runWorker(o);
        else runMain(o);
    }

    static Options parse(String[] args) {
        int nodes = 1, viewerPort = 8090, mcpPort = 8091, seedPort = 0, index = 1, dbPort = 0, consolePort = 8092;
        long parentPid = 0;
        Duration rate = Duration.ofSeconds(6);
        boolean traffic = true, autoReview = true, worker = false, demo = false, autonomy = false, manual = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--cluster" -> nodes = Integer.parseInt(args[++i]);
                case "--viewer-port" -> viewerPort = Integer.parseInt(args[++i]);
                case "--console-port" -> consolePort = Integer.parseInt(args[++i]);
                case "--mcp-port" -> mcpPort = Integer.parseInt(args[++i]);
                case "--seed-port" -> seedPort = Integer.parseInt(args[++i]);
                case "--rate" -> rate = Duration.ofMillis((long) (Double.parseDouble(args[++i]) * 1000));
                case "--no-traffic" -> traffic = false;
                case "--no-auto-review" -> autoReview = false;
                case "--demo" -> demo = true;
                case "--manual" -> { manual = true; demo = true; traffic = false; autoReview = false; }
                case "--autonomy" -> autonomy = true;
                case "--worker" -> worker = true;
                case "--index" -> index = Integer.parseInt(args[++i]);
                case "--db-port" -> dbPort = Integer.parseInt(args[++i]);
                case "--parent-pid" -> parentPid = Long.parseLong(args[++i]);
                case "--help", "-h" -> {
                    System.out.println("""
                            Usage: run-example.sh [--manual] [--cluster N] [--rate SECONDS] [--no-traffic] [--no-auto-review] [--demo]
                                                  [--autonomy] [--viewer-port 8090] [--mcp-port 8091] [--console-port 8092]
                              --manual           nothing moves until you start it: opens on the work map, where you
                                                 start one request at a time and answer the approvals yourself
                              --cluster N        run N nodes (this one and N-1 worker JVMs); turns on demo mode
                              --rate SECONDS     start a return request this often (default 6)
                              --no-traffic       start nothing; drive it yourself
                              --no-auto-review   leave human tasks open
                              --demo             show the "stop node" button even with one node
                              --autonomy         let the refund-approver agent take the desk's review up to 70
                            Model: DURABLE_AGENTS_MODEL=ollama:llama3.2 or openai:gpt-4o-mini (needs OPENAI_API_KEY);
                                   without it the example uses a built-in demo model.""");
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown option " + args[i] + "; try --help");
            }
        }
        return new Options(nodes, viewerPort, mcpPort, seedPort, rate, traffic, autoReview, worker, index, dbPort,
                parentPid, demo || nodes > 1, autonomy, consolePort, manual);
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
        for (int i = 2; i <= o.nodes(); i++) workers.add(startWorker(i, seedPort, pg.port(), o.mcpPort(), mcpToken, o.autonomy()));
        AtomicReference<DurableAgents> ref = new AtomicReference<>();
        DurableAgents runtime = buildLayer(system, o.mcpPort(), mcpToken, ref, o.autonomy(), true);
        if (o.nodes() > 1) waitForWorkers(system, o.nodes() - 1, Duration.ofSeconds(120), log);

        for (String spec : List.of("return-request", "stock-check")) {
            PublishResult published = runtime.workflows().publish(readSpec(spec), "example").toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (!published.published()) throw new IllegalStateException("Workflow " + spec + " is not valid: " + published.validation());
            log.info("Published workflow {} v{} ({})", spec, published.version(), published.validation());
        }

        // The demo's people are signed in from the start. A real app sets presence from its own login and idle state.
        for (Person p : PEOPLE.all()) {
            runtime.directory().setPresence(p.participantId(), com.provenmap.durableagents.participant.Presence.State.AVAILABLE);
        }
        Traffic traffic = new Traffic(runtime);
        // The example shows payloads in the viewer (its data is made up) and gives the scenario panel its traffic.
        DevViewer.start(runtime, new DevViewer.Options("127.0.0.1", o.viewerPort(), o.demo(), "Returns desk", true), traffic)
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
        // The console, with made-up development users. A real application signs people in with OidcAuth or its own
        // ConsoleAuth, and sets a signing key shared by every node.
        Console.builder(runtime, ConsoleAuth.devUsers(
                        DevUser.of("ana", "dev", RoleGrant.of(ConsoleRole.ADMIN)).named("Ana (admin)"),
                        DevUser.of("pia", "dev", RoleGrant.of(ConsoleRole.POLICY_ADMIN)).named("Pia (policy admin)"),
                        DevUser.of("olu", "dev", RoleGrant.of(ConsoleRole.OPERATOR)).named("Olu (operator)"),
                        DevUser.of("finn", "dev", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("finance").upTo("500")))
                                .named("Finn (finance, up to 500)"),
                        DevUser.of("vic", "dev", RoleGrant.of(ConsoleRole.VIEWER)).named("Vic (viewer)")))
                // Where a real application would post to chat or page someone; here the notices go to the log.
                .notifier(new com.provenmap.durableagents.console.Notifier() {
                    @Override
                    public void approvalWaiting(Notice n) {
                        log.info("Console notice: {} ({})", n.title(), n.link());
                    }

                    @Override
                    public void alert(Notice n) {
                        log.warn("Console alert: {} ({})", n.title(), n.link());
                    }

                    @Override
                    public void reviewRequested(Notice n) {
                        log.info("Console review: {} ({})", n.title(), n.link());
                    }
                })
                .options(Console.Options.local(o.consolePort()).withTitle("Returns desk console")
                        .withViewerUrl("http://127.0.0.1:" + o.viewerPort() + "/"))
                .start().toCompletableFuture().get(10, TimeUnit.SECONDS);

        if (o.manual()) {
            // The stock check runs every two minutes; paused, the map stays still until someone starts something.
            var paused = Governance.of(runtime).pauseTrigger(com.provenmap.durableagents.governance.Principal.of("example",
                            RoleGrant.of(ConsoleRole.ADMIN)), "stock-check", "Started with --manual")
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (!paused.done()) log.warn("Could not pause the stock check: {}", paused.message());
        }
        if (o.autoReview()) traffic.startReviewer(Duration.ofSeconds(6), PEOPLE.all());
        if (o.traffic()) traffic.startReturns(o.rate());

        String model = modelName();
        System.out.println();
        System.out.println("  Durable Agents example is running" + (o.nodes() > 1 ? " on " + o.nodes() + " nodes" : "") + ".");
        System.out.println("  Dev viewer:   http://127.0.0.1:" + o.viewerPort() + "/");
        System.out.println("  Console:      http://127.0.0.1:" + o.consolePort() + "/ (users ana, pia, olu, finn, vic; password dev)");
        System.out.println("  MCP endpoint: http://127.0.0.1:" + o.mcpPort() + "/mcp (warehouse tools; bearer token required)");
        System.out.println("  Postgres:     localhost:" + pg.port() + " (embedded, removed on exit)");
        System.out.println("  Model:        " + model + (model.startsWith("demo") ? " (built in; set DURABLE_AGENTS_MODEL to use a real one)" : ""));
        if (o.manual()) System.out.println("  By hand:      nothing runs until you start it from the work map in the dev viewer.");
        else if (o.demo()) System.out.println("  Demo mode:    the floor's scenario panel sets traffic, stops a worker node, faults a robot and more.");
        System.out.println("  Autonomy:     " + (o.autonomy() ? "the refund-approver agent takes reviews up to 70" : "people only (add --autonomy to let an agent take small reviews)"));
        System.out.println("  Press Ctrl+C to stop.");
        System.out.println();
        Thread.currentThread().join();
    }

    // ------------------------------------------------------------------------------------------------
    // Worker nodes
    // ------------------------------------------------------------------------------------------------

    static Process startWorker(int index, int seedPort, int dbPort, int mcpPort, String mcpToken, boolean autonomy) throws IOException {
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> cmd = new ArrayList<>(List.of(java, "-Xmx384m", "-Dnode=node-" + index, "-cp",
                System.getProperty("java.class.path"), Main.class.getName(), "--worker", "--index", String.valueOf(index),
                "--seed-port", String.valueOf(seedPort), "--db-port", String.valueOf(dbPort),
                "--mcp-port", String.valueOf(mcpPort), "--parent-pid", String.valueOf(ProcessHandle.current().pid())));
        if (autonomy) cmd.add("--autonomy");
        ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
        pb.environment().put("DURABLE_AGENTS_EXAMPLE_MCP_TOKEN", mcpToken);
        return pb.start();
    }

    static void runWorker(Options o) throws Exception {
        Logger log = LoggerFactory.getLogger(Main.class);
        if (o.parentPid() > 0) {
            ProcessHandle.of(o.parentPid()).ifPresent(p -> p.onExit().thenRun(() -> Runtime.getRuntime().halt(0)));
        }
        Config db = com.provenmap.durableagents.postgres.PostgresConfig.forDatabase("localhost", o.dbPort(), "postgres", "postgres", "postgres");
        ActorSystem<Void> system = ActorSystem.create(Behaviors.empty(), SYSTEM_NAME, nodeConfig(0, o.seedPort(), db));
        awaitUp(system);
        String token = System.getenv("DURABLE_AGENTS_EXAMPLE_MCP_TOKEN");
        buildLayer(system, o.mcpPort(), token, new AtomicReference<>(), o.autonomy(), false);
        // Registered last: the first node waits for it, so it knows this node's sharding has started.
        DemoNode.install(system, true);
        log.info("Worker node {} joined the cluster", o.index());
        Thread.currentThread().join();
    }

    // ------------------------------------------------------------------------------------------------
    // What every node runs
    // ------------------------------------------------------------------------------------------------

    /** The returns desk. Made up for the demo; only their ids reach the journal. */
    static final StaticPersonDirectory PEOPLE = StaticPersonDirectory.of(
            new Person("asha", "Asha (returns desk)", List.of(Capability.of("approve-refund", Json.object().put("maxAmount", 80))), "desk"),
            new Person("ben", "Ben (returns desk)", List.of(Capability.of("approve-refund", Json.object().put("maxAmount", 150))), "desk"),
            new Person("chen", "Chen (returns lead)", List.of(Capability.of("approve-refund", Json.object().put("maxAmount", 1000)),
                    Capability.of("returns-lead")), "desk"));

    /**
     * @param telemetry whether this node's simulated robots report their position. Every node runs a copy of the
     *                  simulated fleet, so a robot's entity can reach it wherever the entity lives; only the first
     *                  node's copy reports positions.
     */
    static DurableAgents buildLayer(ActorSystem<?> system, int mcpPort, String mcpToken, AtomicReference<DurableAgents> ref,
                                    boolean autonomy, boolean telemetry) throws Exception {
        ToolRegistry tools = new ToolRegistry().registerAnnotated(new ReturnsTools());
        McpClient warehouse = new McpClient(new HttpMcpTransport(URI.create("http://127.0.0.1:" + mcpPort + "/mcp"),
                () -> mcpToken, Duration.ofSeconds(30)));
        warehouse.connect().toCompletableFuture().get(20, TimeUnit.SECONDS);
        McpTools.registerAll(tools, warehouse, "warehouse_").toCompletableFuture().get(20, TimeUnit.SECONDS);

        String model = modelName();
        DurableAgents runtime = DurableAgents.builder(system)
                // The live policy, roles and audit log that the console works through.
                .extension(Governance.extension())
                .modelGateway(modelGateway())
                // Demo prices for the built-in model, so the timeline shows costs. Real models: set your provider's prices.
                .prices(PriceTable.free().price("demo", "0.15", "0.60").price("demo-v2", "0.10", "0.40"))
                .payloadStore(PostgresPayloadStore.forSystem(system))
                .tools(tools)
                // Skills group tools with the instructions and settings that go with them. Agents pick them up
                // directly or through a profile; the console can change a skill's settings while the cluster runs.
                .skill(Skill.builder("orders", "1")
                        .description("Looks up orders and warehouse stock")
                        .tool("lookup_order")
                        .tool("warehouse_stock_level")
                        .build())
                .skill(Skill.builder("carrier-checks", "1")
                        .description("Reads the carrier's tracking record and the customer's past returns")
                        .tool("carrier_tracking")
                        .tool("return_history")
                        .build())
                .skill(Skill.builder("refunds", "1")
                        .description("Issues refunds, asking finance above a limit")
                        .section("refunds", "Refunds", "Refunds up to {{settings.refundLimit}} go through at once; "
                                + "larger ones wait for finance. Tell the customer when a refund waits for approval.")
                        .setting("refundLimit", "number", 50)
                        .tool("issue_refund", ApprovalRule.above("args.amount > settings.refundLimit", "finance"))
                        .build())
                // Every returns agent extends this profile: the model, the order tools and a hard stop on large refunds.
                .profile(AgentProfile.builder("returns-desk", "1")
                        .model(model, null)
                        .skill("orders")
                        .hook(Hooks.beforeToolCall("no-refunds-over-500", (ctx, tool, args) ->
                                "issue_refund".equals(tool) && args.path("amount").asDouble() > 500
                                        ? HookDecision.deny("Refunds over 500 go through the returns manager, not the assistant")
                                        : HookDecision.proceed()))
                        .build())
                .agent(AgentDefinition.builder("returns-classifier", "2")
                        .purpose("Reads a return request, checks what it needs, and says what kind it is and whether it is refundable")
                        .prompt("returns-classifier", "2", """
                                You classify product return requests for an online store.
                                Read the order id, the customer's reason and the amount, then check what you need \
                                before deciding: the order, the carrier's tracking record, the customer's recent \
                                returns, or whether a replacement is in stock. Skip checks a low-value claim does not need.
                                Answer with only a JSON object: {"category": one of "damaged", "wrong_item", \
                                "late_delivery", "changed_mind"; "refundable": true or false; "reason": one short sentence}.
                                Changed-mind returns are refundable only up to 30, and not for customers with 4 or \
                                more returns in 90 days. Late deliveries are refundable only if the carrier shows them late.""")
                        .extend("returns-desk")
                        .skill("carrier-checks")
                        .outputType(Classification.class)
                        .modelRetries(new RetryPolicy(3, Duration.ofSeconds(1), Duration.ofSeconds(8)))
                        .build())
                .agent(AgentDefinition.builder("returns-assistant", "1")
                        .purpose("Chats with customers about their orders and can refund them")
                        .prompt("returns-assistant", "1", """
                                You are the returns assistant of an online store. Be brief and friendly.
                                Look orders up before answering. Check stock with the warehouse tool when asked about \
                                replacements. Refund only when the customer asks for it and the order was delivered.""")
                        .extend("returns-desk")
                        .skill("refunds")
                        .agent(AgentCall.to("carrier-desk").timeout(Duration.ofMinutes(1)).maxSpend("0.05"))
                        .budget(Budget.unlimited().perSession(20_000, null))
                        .build())
                .agent(AgentDefinition.builder("carrier-desk", "1")
                        .prompt("carrier-desk", "1", """
                                You track parcels for the returns desk. Read the carrier's tracking record for the order \
                                and say in one sentence where the parcel is.""")
                        .purpose("Says where a customer's parcel is, from the carrier's tracking record")
                        .extend("returns-desk")
                        .skill("carrier-checks")
                        .build())
                .agent(AgentDefinition.builder("returns-planner", "1")
                        .purpose("Writes the steps to resolve a wrong item; the workflow checks and runs them")
                        .prompt("returns-planner", "1", """
                                You plan how to resolve a return. You get a goal, the order, the node types and tools you                                 may use, and the schema of a plan. Check the order and the stock first, then answer with                                 only the plan as a JSON object: {"start": first node id, "nodes": [...]}. Use only the                                 allowed tools. Every path must end in an end node.""")
                        .extend("returns-desk")
                        .outputSchema(Json.parse("""
                                {"type":"object","required":["start","nodes"],
                                 "properties":{"start":{"type":"string"},"nodes":{"type":"array"}}}"""))
                        .build())
                .agent(AgentDefinition.builder("refund-approver", "1")
                        .purpose("Approves refunds up to 70 in a person's place, only when the example runs with --autonomy")
                        .prompt("refund-approver", "1", """
                                You approve refunds for the returns desk. You get the order id, the amount and the category.                                 Answer with only a JSON object: {"decision": "APPROVE" or "REJECT", "note": one short sentence}.""")
                        .model(model)
                        .capability(Capability.of("approve-refund", Json.object().put("maxAmount", 70)))
                        .outputSchema(Json.parse("""
                                {"type":"object","required":["decision"],
                                 "properties":{"decision":{"enum":["APPROVE","REJECT"]},"note":{"type":"string"}}}"""))
                        .build())
                .externalTasks("carrier", new Carrier(ref))
                .people(PEOPLE)
                // Autonomy is a policy, not a spec change: the same task node goes to a person or to the agent.
                .assignmentPolicy(autonomy ? AssignmentPolicy.AS_DECLARED : AssignmentPolicy.NO_AGENTS)
                .trigger(Trigger.onEvent("return-requested").named("return-requested").startWorkflow("return-request")
                        .instanceId("'return-ev-' & key").input("payload").subject("'customer-of-' & payload.orderId").build())
                .trigger(Trigger.every(Duration.ofMinutes(2)).named("stock-check").startWorkflow("stock-check")
                        .missedRuns(Trigger.MissedRuns.SKIP).build())
                .fleet(SimulatedFleet.TYPE, fleet(telemetry))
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

    /**
     * Five shelving robots. Each task takes about three seconds of simulated work. A robot with a task is busy, and a
     * task node finds no robot when all are busy (it then goes to the {@code shelve} role inbox), so the fleet is sized
     * for the traffic.
     */
    static SimulatedFleet fleet(boolean telemetry) {
        List<RobotInfo> robots = new ArrayList<>();
        for (String id : List.of("shelf-bot-1", "shelf-bot-2", "shelf-bot-3", "shelf-bot-4", "shelf-bot-5")) {
            robots.add(new RobotInfo(id, List.of(Capability.of("shelve")), "warehouse"));
        }
        return new SimulatedFleet(robots, Duration.ofSeconds(3), telemetry ? Duration.ofSeconds(2) : null);
    }

    static JsonNode readSpec(String id) throws IOException {
        try (InputStream in = Main.class.getResourceAsStream("/com/provenmap/durableagents/example/" + id + ".json")) {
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
