package com.provenmap.kin;

import com.provenmap.kin.activity.ActivityFeed;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.AgentRegistry;
import com.provenmap.kin.agent.internal.AgentControlCache;
import com.provenmap.kin.agent.internal.AgentControlEntity;
import com.provenmap.kin.agent.internal.AgentSessionEntity;
import com.provenmap.kin.agent.internal.BudgetEntity;
import com.provenmap.kin.agent.internal.SessionCommand;
import com.provenmap.kin.approval.ApprovalPolicy;
import com.provenmap.kin.expr.ExpressionEngine;
import com.provenmap.kin.expr.JsonataExpressionEngine;
import com.provenmap.kin.inbox.InboxIndexEntity;
import com.provenmap.kin.inbox.TaskEntity;
import com.provenmap.kin.inbox.TaskInboxEntity;
import com.provenmap.kin.participant.internal.DirectoryEntity;
import com.provenmap.kin.internal.Services;
import com.provenmap.kin.model.ModelGateway;
import com.provenmap.kin.model.PriceTable;
import com.provenmap.kin.payload.InMemoryPayloadStore;
import com.provenmap.kin.payload.PayloadStore;
import com.provenmap.kin.replay.Replay;
import com.provenmap.kin.telemetry.Telemetry;
import com.provenmap.kin.tool.ToolRegistry;
import com.provenmap.kin.workflow.ExternalTaskHandler;
import com.provenmap.kin.workflow.internal.EventWaitEntity;
import com.provenmap.kin.workflow.internal.SpecEntity;
import com.provenmap.kin.workflow.internal.WorkflowCommand;
import com.provenmap.kin.workflow.internal.WorkflowEntity;
import io.opentelemetry.api.OpenTelemetry;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.cluster.sharding.typed.ClusterShardingSettings;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;
import org.apache.pekko.cluster.sharding.typed.javadsl.Entity;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.apache.pekko.cluster.MemberStatus;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * The Kin runtime on one node.
 *
 * <p>The simple start: the library creates and closes its own actor system, and lets one instance at a time run on
 * the database.
 *
 * <pre>{@code
 * try (Kin runtime = Kin.on(Postgres.at(url, user, password))
 *         .modelGateway(gateway)
 *         .tools(tools)
 *         .agent(customerService)
 *         .start()) {
 *     TurnResult r = runtime.agents().ask("customer-service", "session-1", "Where is my order?").toCompletableFuture().join();
 * }
 * }</pre>
 *
 * <p>Applications that already run Apache Pekko pass their actor system instead, and build the runtime on every
 * node of the cluster with the same agents, tools and handlers:
 *
 * <pre>{@code
 * Kin runtime = Kin.builder(system)
 *     .modelGateway(gateway)
 *     .payloadStore(store)
 *     .tools(tools)
 *     .agent(customerService)
 *     .start();
 * }</pre>
 */
public final class Kin implements AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Kin.class);

    private enum State { BUILT, RUNNING, STOPPED }

    private final Services services;
    private final Agents agents;
    private final Workflows workflows;
    private final Tasks tasks;
    private final Directory directory;
    private final Replay replay;
    private final java.util.List<com.provenmap.kin.extension.RuntimeExtension> extensions;
    private final Builder plan;
    private final boolean ownsSystem;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile com.provenmap.kin.extension.ExtensionCheck extensionCheck;
    private volatile com.provenmap.kin.storage.InstanceGuard guard;
    private volatile com.provenmap.kin.storage.ClusterNodes nodes;
    private volatile State state = State.BUILT;
    private volatile String stoppedBecause;

    private Kin(Services services, java.util.List<com.provenmap.kin.extension.RuntimeExtension> extensions,
                          Builder plan, boolean ownsSystem) {
        this.services = services;
        this.agents = new Agents(services);
        this.workflows = new Workflows(services);
        this.tasks = new Tasks(services);
        this.directory = new Directory(services);
        this.replay = new Replay(services);
        this.extensions = java.util.List.copyOf(extensions);
        this.plan = plan;
        this.ownsSystem = ownsSystem;
    }

    /**
     * Other cluster nodes that run different extensions from this one, with theirs. It should be empty: every node
     * must add the same extensions, or sessions on some nodes run without them. A difference is also logged as an
     * error and put on the activity feed as {@code ExtensionsDiffer}.
     */
    public java.util.Map<String, java.util.List<String>> extensionDifferences() {
        com.provenmap.kin.extension.ExtensionCheck check = extensionCheck;
        return check == null ? java.util.Map.of() : check.differences();
    }

    /** The registered extension of this type, such as the governance module's. */
    public <T extends com.provenmap.kin.extension.RuntimeExtension> java.util.Optional<T> extension(Class<T> type) {
        return extensions.stream().filter(type::isInstance).map(type::cast).findFirst();
    }

    /** For applications that create the actor system themselves. The application also stops it. */
    public static Builder builder(ActorSystem<?> system) {
        return new Builder(system, null);
    }

    /**
     * The simple start: the library creates its own actor system on this storage, such as
     * {@code Postgres.at(url, user, password)}, and stops it in {@link #close()}. One instance at a time runs on
     * the database; a second one waits for the first to stop.
     */
    public static Builder on(com.provenmap.kin.storage.Storage storage) {
        return new Builder(null, java.util.Objects.requireNonNull(storage, "storage"));
    }

    /** True from the end of {@link #start()} until the runtime stops. */
    public boolean running() {
        return state == State.RUNNING;
    }

    /** Why the runtime stopped, if it has. */
    public java.util.Optional<String> stoppedBecause() {
        return java.util.Optional.ofNullable(stoppedBecause);
    }

    private void markStopped(String reason) {
        if (state == State.STOPPED) return;
        stoppedBecause = reason;
        state = State.STOPPED;
        services.stopped(reason);
    }

    /**
     * Stops the runtime. If the library created the actor system ({@link #on}), this stops it, waits for it and
     * releases the database's lease so that the next instance starts without waiting. If the application created
     * the actor system ({@link #builder}), this leaves it running: the application stops it.
     */
    @Override
    public void close() {
        if (!ownsSystem || !closed.compareAndSet(false, true)) return;
        ActorSystem<?> system = services.system;
        Duration limit = system.settings().config().getDuration("kin.close-timeout");
        system.terminate();
        try {
            system.getWhenTerminated().toCompletableFuture().get(limit.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            log.warn("The actor system did not stop within {}: {}", limit, e.toString());
        }
        markStopped("It was closed");
        com.provenmap.kin.storage.InstanceGuard g = guard;
        if (g != null) g.release();
        com.provenmap.kin.storage.ClusterNodes n = nodes;
        if (n != null) n.leave();
    }

    private static void createTables(Builder b, ActorSystem<?> system) {
        try {
            b.storage.createTables(system).toCompletableFuture().get(60, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while creating tables in " + b.storage.describe(), e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            Throwable cause = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("Could not create the tables in " + b.storage.describe() + ": " + cause, cause);
        }
    }

    /**
     * Joins the other nodes recorded in the database, or forms the cluster if this node is the oldest one there.
     * Returns when this node is a member.
     */
    private void joinCluster(Builder b, ActorSystem<?> system) {
        com.provenmap.kin.storage.ClusterNodes n = b.storage.clusterNodes(system);
        n.onLost(reason -> {
            log.error("Stopping the runtime: {}", reason);
            markStopped(reason);
            system.terminate();
        });
        Cluster cluster = Cluster.get(system);
        String self = cluster.selfMember().address().toString();
        java.util.List<String> seeds = n.register(self, b.waitForOtherInstance);
        nodes = n;
        org.apache.pekko.actor.CoordinatedShutdown.get(system).addTask(
                org.apache.pekko.actor.CoordinatedShutdown.PhaseActorSystemTerminate(), "kin-leave-nodes", () -> {
                    n.leave();
                    return java.util.concurrent.CompletableFuture.completedFuture(org.apache.pekko.Done.getInstance());
                });
        Duration limit = system.settings().config().getDuration("kin.cluster-join-timeout");
        long deadline = System.nanoTime() + limit.toNanos();
        long nextLook = 0;
        java.util.List<String> joining = null;
        while (cluster.selfMember().status() != MemberStatus.up()) {
            if (System.nanoTime() >= nextLook) {
                // A node that died without leaving stays listed until its heartbeat is old; look again until it is gone.
                if (joining != null) seeds = n.live();
                if (!seeds.equals(joining)) {
                    joining = seeds;
                    log.info("Joining the cluster through {}", seeds.get(0).equals(self) && seeds.size() == 1 ? "this node, the first" : seeds);
                    cluster.manager().tell(new org.apache.pekko.cluster.typed.JoinSeedNodes(
                            seeds.stream().map(org.apache.pekko.actor.AddressFromURIString::parse).toList()));
                }
                nextLook = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            }
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("This node (" + self + ") could not join the other nodes within "
                        + limit.toSeconds() + " seconds: " + seeds + ". Every node must be able to reach every other "
                        + "node on its cluster port. Where the host does not allow that, run one instance without clustering");
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while joining the cluster", e);
            }
        }
    }

    /**
     * When the actor system stops in an orderly way, gives running tool calls time to finish before the sessions
     * and workflows stop, so that their results are recorded.
     */
    private static void waitForToolCallsAtShutdown(Services svc, ActorSystem<?> system) {
        Duration wait = system.settings().config().getDuration("kin.shutdown-wait");
        org.apache.pekko.actor.CoordinatedShutdown.get(system).addTask(
                org.apache.pekko.actor.CoordinatedShutdown.PhaseServiceRequestsDone(), "kin-finish-tool-calls", () -> {
                    svc.drain();
                    int running = svc.runningToolCalls();
                    if (running == 0 || wait.isZero()) {
                        return java.util.concurrent.CompletableFuture.completedFuture(org.apache.pekko.Done.getInstance());
                    }
                    log.info("Stopping: waiting up to {} seconds for {} running tool calls to finish", wait.toSeconds(), running);
                    java.util.concurrent.CompletableFuture<org.apache.pekko.Done> done = new java.util.concurrent.CompletableFuture<>();
                    long deadline = System.nanoTime() + wait.toNanos();
                    Thread waiter = new Thread(() -> {
                        try {
                            while (svc.runningToolCalls() > 0 && System.nanoTime() < deadline) Thread.sleep(50);
                            int left = svc.runningToolCalls();
                            if (left > 0) {
                                log.warn("{} tool calls were still running after {} seconds. Those that cannot be "
                                        + "repeated safely go to a person when their session or workflow starts again", left, wait.toSeconds());
                            } else {
                                Thread.sleep(250); // the results are being written to the journal
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            done.complete(org.apache.pekko.Done.getInstance());
                        }
                    }, "kin-shutdown-wait");
                    waiter.setDaemon(true);
                    waiter.start();
                    return done;
                });
    }

    /**
     * Starts the runtime built by {@link Builder#build()}: takes the database's lease and creates missing tables
     * (simple start only), joins the cluster, and starts sessions, workflows and the work left over from the last
     * run. Calling it again does nothing.
     */
    public synchronized Kin start() {
        if (state == State.RUNNING) return this;
        if (state == State.STOPPED || closed.get()) {
            throw new IllegalStateException("The runtime has stopped and cannot be started again"
                    + (stoppedBecause == null ? "" : ": " + stoppedBecause));
        }
        Builder b = plan;
        Services svc = services;
        ActorSystem<?> system = svc.system;
        Duration ask = svc.askTimeout;
        ActivityFeed activity = svc.activity;
        AgentControlCache control = svc.control;
        AgentRegistry agentRegistry = svc.agents;
        if (b.storage != null) createTables(b, system);
        if (b.storage != null && !b.clustered) {
            com.provenmap.kin.storage.InstanceGuard g = b.storage.guard(system);
            g.onLost(reason -> {
                log.error("Stopping the runtime: {}", reason);
                markStopped(reason);
                system.terminate();
            });
            g.acquire(b.waitForOtherInstance);
            guard = g;
            // Also released when the JVM's shutdown hook stops the actor system without close().
            org.apache.pekko.actor.CoordinatedShutdown.get(system).addTask(
                    org.apache.pekko.actor.CoordinatedShutdown.PhaseActorSystemTerminate(), "kin-release-lease", () -> {
                        g.release();
                        return java.util.concurrent.CompletableFuture.completedFuture(org.apache.pekko.Done.getInstance());
                    });
        }
        system.getWhenTerminated().thenRun(() -> markStopped("The actor system stopped"));
        waitForToolCallsAtShutdown(svc, system);
        if (b.clustered) joinCluster(b, system);
        if (b.joinSelf) {
            Cluster cluster = Cluster.get(system);
            if (cluster.selfMember().status() == MemberStatus.removed()
                    || cluster.selfMember().status() != MemberStatus.up()) {
                cluster.manager().tell(Join.create(cluster.selfMember().address()));
            }
        }
        svc.started();
        b.startWork(this, svc, system, ask, activity, control, agentRegistry);
        state = State.RUNNING;
        return this;
    }

    public Agents agents() {
        return agents;
    }

    public Workflows workflows() {
        return workflows;
    }

    public Tasks tasks() {
        return tasks;
    }

    /** Robot entities: their last reported state, presence and current task. */
    public Robots robots() {
        return new Robots(services);
    }

    /** Agents, robots and people who can take work. */
    public Directory directory() {
        return directory;
    }

    public Replay replay() {
        return replay;
    }

    public ActivityFeed activity() {
        return services.activity;
    }

    public AgentRegistry registry() {
        return services.agents;
    }

    /** The skills and profiles agents are built from. */
    public com.provenmap.kin.skill.SkillRegistry skills() {
        return services.skills;
    }

    public ToolRegistry tools() {
        return services.tools;
    }

    public ActorSystem<?> system() {
        return services.system;
    }

    /** Deletes every payload of a data subject. The journal is untouched; affected sessions become not replayable. */
    public CompletionStage<Integer> erase(String subjectId) {
        return services.payloads.eraseSubject(subjectId);
    }

    /** For the library's own modules (viewer, replay). Not a stable API. */
    public Services services() {
        return services;
    }

    public static final class Builder {
        private final ActorSystem<?> system;
        private final com.provenmap.kin.storage.Storage storage;
        private final Map<String, Object> settings = new java.util.LinkedHashMap<>();
        private Duration waitForOtherInstance = Duration.ofSeconds(60);
        private boolean clustered;
        private final AgentRegistry agents = new AgentRegistry();
        private final java.util.List<AgentDefinition> definitions = new java.util.ArrayList<>();
        private final com.provenmap.kin.skill.SkillRegistry skills = new com.provenmap.kin.skill.SkillRegistry();
        private ToolRegistry tools = new ToolRegistry();
        private ModelGateway models;
        private PriceTable prices = PriceTable.free();
        private PayloadStore payloads;
        private ApprovalPolicy approvals = ApprovalPolicy.DECLARED;
        private ExpressionEngine expressions = new JsonataExpressionEngine();
        private KinListener listener = KinListener.NONE;
        private Telemetry telemetry;
        private Clock clock = Clock.systemUTC();
        private final Map<String, ExternalTaskHandler> external = new HashMap<>();
        private Duration idleTimeout;
        private Duration askTimeout;
        private String role;
        private boolean joinSelf = false;
        private com.provenmap.kin.participant.PersonDirectory people = com.provenmap.kin.participant.PersonDirectory.NONE;
        private com.provenmap.kin.participant.AssignmentPolicy assignmentPolicy = com.provenmap.kin.participant.AssignmentPolicy.AS_DECLARED;
        private final java.util.List<com.provenmap.kin.trigger.Trigger> triggers = new java.util.ArrayList<>();
        private final java.util.List<com.provenmap.kin.trigger.EventSource> eventSources = new java.util.ArrayList<>();
        private final java.util.List<Services.Fleet> fleets = new java.util.ArrayList<>();
        private final java.util.List<com.provenmap.kin.extension.RuntimeExtension> extensions = new java.util.ArrayList<>();

        private Builder(ActorSystem<?> system, com.provenmap.kin.storage.Storage storage) {
            this.system = system;
            this.storage = storage;
        }

        /**
         * Simple start only: a Pekko or library setting for the actor system the library creates, such as
         * {@code "kin.ask-timeout"}. It wins over {@code application.conf}; the storage's settings and
         * the cluster provider win over both.
         */
        public Builder setting(String path, Object value) {
            requireStorage("setting");
            settings.put(path, value);
            return this;
        }

        /**
         * Simple start only: how long {@code start()} waits for another instance on the same database to stop,
         * before it fails. 60 seconds unless set.
         */
        public Builder waitForOtherInstance(Duration wait) {
            requireStorage("waitForOtherInstance");
            this.waitForOtherInstance = java.util.Objects.requireNonNull(wait, "wait");
            return this;
        }

        /**
         * Simple start only: lets several instances run on the database as one cluster. Each instance records its
         * address in the database and finds the others there, so nothing else is needed to form the cluster.
         * Every instance must turn this on, and must be able to reach every other one on {@code port}; the port
         * must not be reachable from outside. Without it, one instance runs at a time.
         *
         * @param hostname the name or address other instances reach this one at; null for this machine's address
         * @param port     the port the instances talk to each other on
         */
        public Builder cluster(String hostname, int port) {
            requireStorage("cluster");
            String host = hostname;
            if (host == null || host.isBlank()) {
                try {
                    host = java.net.InetAddress.getLocalHost().getHostAddress();
                } catch (java.net.UnknownHostException e) {
                    throw new IllegalStateException("This machine's address could not be found. Give the hostname "
                            + "other instances reach this one at", e);
                }
            }
            settings.put("pekko.remote.artery.canonical.hostname", host);
            settings.put("pekko.remote.artery.canonical.port", port);
            clustered = true;
            return this;
        }

        private void requireStorage(String method) {
            if (storage == null) {
                throw new IllegalStateException(method + "(...) is for Kin.on(storage). With builder(system), "
                        + "the application configures its own actor system");
            }
        }

        /**
         * Adds an add-on module, such as governance ({@code Governance.extension()} in
         * {@code kin-governance}). Every node of a cluster must add the same extensions.
         */
        public Builder extension(com.provenmap.kin.extension.RuntimeExtension extension) {
            if (extensions.stream().anyMatch(e -> e.getClass() == extension.getClass())) {
                throw new IllegalStateException("Extension " + extension.getClass().getName() + " is already added");
            }
            extensions.add(extension);
            return this;
        }

        /** Registers an agent version. One that uses profiles or skills is resolved when the runtime starts. */
        public Builder agent(AgentDefinition def) {
            definitions.add(def);
            return this;
        }

        /** Registers a skill version that agents and profiles can use. */
        public Builder skill(com.provenmap.kin.skill.Skill skill) {
            skills.register(skill);
            return this;
        }

        /** Registers a profile version that agents and other profiles can extend. */
        public Builder profile(com.provenmap.kin.skill.AgentProfile profile) {
            skills.register(profile);
            return this;
        }

        public Builder systemPrompt(com.provenmap.kin.agent.PromptTemplate p) {
            agents.registerPrompt(p);
            return this;
        }

        public Builder tools(ToolRegistry registry) {
            this.tools = registry;
            return this;
        }

        public Builder modelGateway(ModelGateway gateway) {
            this.models = gateway;
            return this;
        }

        public Builder prices(PriceTable table) {
            this.prices = table;
            return this;
        }

        /** Where payload text is kept. Defaults to memory, which only works in a single JVM. */
        public Builder payloadStore(PayloadStore store) {
            this.payloads = store;
            return this;
        }

        public Builder approvalPolicy(ApprovalPolicy policy) {
            this.approvals = policy;
            return this;
        }

        public Builder expressionEngine(ExpressionEngine engine) {
            this.expressions = engine;
            return this;
        }

        public Builder listener(KinListener l) {
            this.listener = l;
            return this;
        }

        public Builder openTelemetry(OpenTelemetry otel) {
            this.telemetry = new Telemetry(otel);
            return this;
        }

        public Builder clock(Clock c) {
            this.clock = c;
            return this;
        }

        /** Registers the handler for a workflow's external task nodes with {@code system}. */
        public Builder externalTasks(String systemName, ExternalTaskHandler handler) {
            external.put(systemName, handler);
            return this;
        }

        /** The people who can take task nodes' tasks. Their capabilities are registered in the directory at start. */
        public Builder people(com.provenmap.kin.participant.PersonDirectory directory) {
            this.people = directory;
            return this;
        }

        /** Which kinds of participant may take each task node's task, read at assignment time. */
        public Builder assignmentPolicy(com.provenmap.kin.participant.AssignmentPolicy policy) {
            this.assignmentPolicy = policy;
            return this;
        }

        /** Starts a workflow or a session on an event or a schedule. Register the same triggers on every node. */
        public Builder trigger(com.provenmap.kin.trigger.Trigger t) {
            triggers.add(t);
            return this;
        }

        /** A durable source of domain events, started once this node's runtime is up. */
        public Builder eventSource(com.provenmap.kin.trigger.EventSource source) {
            eventSources.add(source);
            return this;
        }

        /**
         * Robots of one type, reached through a connector. Each robot gets an entity and is registered in the
         * directory with its capabilities, so task nodes with {@code kinds: ["robot"]} can choose it.
         */
        public <S, R> Builder fleet(com.provenmap.kin.robot.RobotType<S, R> type, com.provenmap.kin.robot.FleetConnector<R> connector) {
            fleets.add(new Services.Fleet(type, connector));
            return this;
        }

        /** Runs sessions and workflows only on cluster members with this role. */
        public Builder role(String clusterRole) {
            this.role = clusterRole;
            return this;
        }

        /** Single-node mode: the node forms a cluster of one by joining itself. */
        public Builder singleNode() {
            this.joinSelf = true;
            return this;
        }

        @SuppressWarnings("unchecked")
        private static <R> void startFleet(ClusterSharding sharding, Services svc, Services.Fleet f) {
            com.provenmap.kin.robot.FleetConnector<R> c = (com.provenmap.kin.robot.FleetConnector<R>) f.connector();
            svc.addFleet(f);
            for (com.provenmap.kin.robot.RobotInfo r : c.robots()) {
                svc.addRobot(r.id(), f);
                sharding.entityRefFor(DirectoryEntity.TYPE_KEY, "robot").tell(new DirectoryEntity.Register(
                        new com.provenmap.kin.participant.Registration(com.provenmap.kin.participant.ParticipantId.robot(r.id()),
                                r.capabilities(), r.location(), true), svc.system.ignoreRef()));
            }
            c.subscribe(new com.provenmap.kin.robot.FleetConnector.Listener<R>() {
                @Override
                public void onReport(String robotId, R report) {
                    sharding.entityRefFor(com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY, robotId)
                            .tell(new com.provenmap.kin.robot.internal.RobotEntity.Report(com.provenmap.kin.json.Json.toJson(report)));
                }

                @Override
                public void onConnection(String robotId, boolean online) {
                    sharding.entityRefFor(com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY, robotId)
                            .tell(new com.provenmap.kin.robot.internal.RobotEntity.Connection(online));
                }

                @Override
                public void onConnected(String robotId, java.util.List<String> heldTaskIds, boolean paused) {
                    sharding.entityRefFor(com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY, robotId)
                            .tell(new com.provenmap.kin.robot.internal.RobotEntity.Connected(heldTaskIds, paused));
                }

                @Override
                public CompletionStage<Void> onTaskUpdate(String robotId, com.provenmap.kin.robot.TaskUpdate update) {
                    return sharding.entityRefFor(com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY, robotId)
                            .<org.apache.pekko.Done>ask(r -> new com.provenmap.kin.robot.internal.RobotEntity.Update(update, r), svc.askTimeout)
                            .thenApply(done -> null);
                }

                @Override
                public void onHeartbeat(String robotId) {
                    sharding.entityRefFor(com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY, robotId)
                            .tell(new com.provenmap.kin.robot.internal.RobotEntity.Heartbeat());
                }
            });
        }

        /** Builds the runtime and starts it. If starting fails, the runtime is closed before the error is thrown. */
        public Kin start() {
            Kin runtime = build();
            try {
                return runtime.start();
            } catch (RuntimeException | Error e) {
                try {
                    runtime.close();
                } catch (RuntimeException closing) {
                    e.addSuppressed(closing);
                }
                throw e;
            }
        }

        /**
         * Builds the runtime without starting it. No session or workflow runs yet, and calls to agents, workflows
         * and tasks fail with "not started" until {@link Kin#start()}. Use it when other objects need the
         * runtime before the application is ready to run it, as a dependency injection container does.
         */
        public Kin build() {
            if (models == null) throw new IllegalStateException("A model gateway is required");
            // Resolve every agent version against its profiles and skills; any conflict stops the build.
            for (AgentDefinition def : definitions) {
                agents.register(com.provenmap.kin.skill.DefinitionResolver.resolve(def, skills));
            }
            boolean owns = storage != null;
            ActorSystem<?> system = owns
                    ? ActorSystem.create(org.apache.pekko.actor.typed.javadsl.Behaviors.empty(), "kin",
                            com.provenmap.kin.internal.SimpleStart.config(storage, settings))
                    : this.system;
            try {
                if (owns) joinSelf = !clustered;
                var config = system.settings().config();
                Duration idle = idleTimeout != null ? idleTimeout : config.getDuration("kin.session-idle-timeout");
                Duration ask = askTimeout != null ? askTimeout : config.getDuration("kin.ask-timeout");
                boolean crash = config.getBoolean("kin.allow-simulated-crash");
                PayloadStore store = payloads != null ? payloads : owns ? storage.payloadStore(system) : new InMemoryPayloadStore();
                ActivityFeed activity = new ActivityFeed(system);
                AgentControlCache control = new AgentControlCache(system);
                com.provenmap.kin.extension.RuntimeOverrides overrides = com.provenmap.kin.extension.RuntimeOverrides.all(
                        extensions.stream().map(com.provenmap.kin.extension.RuntimeExtension::overrides).toList());
                Services svc = new Services(system, agents, tools, models, prices, store, approvals, expressions, listener, activity,
                        telemetry != null ? telemetry : new Telemetry(), control, clock, external, idle, ask, crash, people,
                        assignmentPolicy, new com.provenmap.kin.trigger.internal.Triggers(triggers), skills, overrides);
                return new Kin(svc, extensions, this, owns);
            } catch (RuntimeException | Error e) {
                if (owns) system.terminate();
                throw e;
            }
        }

        private void startWork(Kin runtime, Services svc, ActorSystem<?> system, Duration ask, ActivityFeed activity,
                               AgentControlCache control, AgentRegistry agents) {
            ClusterSharding sharding = ClusterSharding.get(system);
            ClusterShardingSettings remember = ClusterShardingSettings.create(system).withRememberEntities(true)
                    .withRememberEntitiesStoreMode(ClusterShardingSettings.rememberEntitiesStoreModeEventSourced());
            Entity<SessionCommand, ?> sessions = Entity.of(AgentSessionEntity.TYPE_KEY, ec -> com.provenmap.kin.internal.HeldUntilReady.of(
                            svc.overrides.ready(), () -> AgentSessionEntity.create(ec, svc)))
                    .withSettings(remember);
            Entity<WorkflowCommand, ?> workflows = Entity.of(WorkflowEntity.TYPE_KEY, ec -> com.provenmap.kin.internal.HeldUntilReady.of(
                            svc.overrides.ready(), () -> WorkflowEntity.create(ec, svc)))
                    .withSettings(remember);
            Entity<BudgetEntity.Command, ?> budgets = Entity.of(BudgetEntity.TYPE_KEY, ec -> BudgetEntity.create(ec.getEntityId()));
            Entity<AgentControlEntity.Command, ?> controls = Entity.of(AgentControlEntity.TYPE_KEY,
                    ec -> AgentControlEntity.create(ec.getEntityId(), control::publish, activity));
            Entity<TaskInboxEntity.Command, ?> inbox = Entity.of(TaskInboxEntity.TYPE_KEY, ec -> TaskInboxEntity.create(ec.getEntityId()));
            Entity<TaskEntity.Command, ?> taskEntities = Entity.of(TaskEntity.TYPE_KEY, ec -> TaskEntity.create(ec.getEntityId(), svc));
            Entity<InboxIndexEntity.Command, ?> inboxIndex = Entity.of(InboxIndexEntity.TYPE_KEY, ec -> InboxIndexEntity.create(ec.getEntityId()));
            Entity<DirectoryEntity.Command, ?> directories = Entity.of(DirectoryEntity.TYPE_KEY, ec -> DirectoryEntity.create(ec.getEntityId()));
            Entity<com.provenmap.kin.trigger.internal.ScheduleEntity.Command, ?> schedules = Entity.of(
                    com.provenmap.kin.trigger.internal.ScheduleEntity.TYPE_KEY,
                    ec -> com.provenmap.kin.trigger.internal.ScheduleEntity.create(ec.getEntityId(), svc)).withSettings(remember);
            Entity<com.provenmap.kin.robot.internal.RobotEntity.Command, ?> robots = Entity.of(
                    com.provenmap.kin.robot.internal.RobotEntity.TYPE_KEY,
                    ec -> com.provenmap.kin.robot.internal.RobotEntity.create(ec.getEntityId(), svc));
            Entity<SpecEntity.Command, ?> specs = Entity.of(SpecEntity.TYPE_KEY, ec -> SpecEntity.create(ec.getEntityId()));
            Entity<EventWaitEntity.Command, ?> waits = Entity.of(EventWaitEntity.TYPE_KEY, ec -> EventWaitEntity.create(ec.getEntityId()));
            if (role != null) {
                sessions = sessions.withRole(role);
                workflows = workflows.withRole(role);
                budgets = budgets.withRole(role);
                controls = controls.withRole(role);
                inbox = inbox.withRole(role);
                taskEntities = taskEntities.withRole(role);
                inboxIndex = inboxIndex.withRole(role);
                directories = directories.withRole(role);
                schedules = schedules.withRole(role);
                robots = robots.withRole(role);
                specs = specs.withRole(role);
                waits = waits.withRole(role);
            }
            sharding.init(sessions);
            sharding.init(workflows);
            sharding.init(budgets);
            sharding.init(controls);
            sharding.init(inbox);
            sharding.init(taskEntities);
            sharding.init(inboxIndex);
            sharding.init(directories);
            sharding.init(schedules);
            sharding.init(robots);
            sharding.init(specs);
            sharding.init(waits);
            com.provenmap.kin.extension.ExtensionContext ectx = new com.provenmap.kin.extension.ExtensionContext(system, sharding,
                    activity, ask, remember, role);
            for (com.provenmap.kin.extension.RuntimeExtension e : extensions) e.start(ectx);

            // Fill this node's copy of each agent type's operator status.
            for (String type : agents.types()) {
                sharding.entityRefFor(AgentControlEntity.TYPE_KEY, type)
                        .<AgentControlEntity.Status>ask(AgentControlEntity.GetStatus::new, ask)
                        .thenAccept(control::put);
            }
            // Register people and agents that declare capabilities. Registering again is a no-op.
            for (com.provenmap.kin.participant.Person p : people.all()) {
                sharding.entityRefFor(DirectoryEntity.TYPE_KEY, "person").tell(new DirectoryEntity.Register(p.registration(),
                        system.ignoreRef()));
            }
            for (String type : agents.types()) {
                AgentDefinition def = agents.latest(type).orElse(null);
                if (def == null || def.capabilities().isEmpty()) continue;
                sharding.entityRefFor(DirectoryEntity.TYPE_KEY, "agent").tell(new DirectoryEntity.Register(
                        new com.provenmap.kin.participant.Registration(com.provenmap.kin.participant.ParticipantId.agent(type),
                                def.capabilities(), null, true), system.ignoreRef()));
            }
            for (com.provenmap.kin.trigger.Trigger t : triggers) {
                if (t.kind() == com.provenmap.kin.trigger.Trigger.Kind.SCHEDULE) {
                    sharding.entityRefFor(com.provenmap.kin.trigger.internal.ScheduleEntity.TYPE_KEY, t.name())
                            .tell(new com.provenmap.kin.trigger.internal.ScheduleEntity.Wake());
                }
            }
            for (Services.Fleet f : fleets) startFleet(sharding, svc, f);
            runtime.extensionCheck = new com.provenmap.kin.extension.ExtensionCheck(system, activity, extensions);
            for (com.provenmap.kin.trigger.EventSource src : eventSources) {
                src.start((type, key, payload) -> runtime.workflows().publishEvent(type, key, payload));
            }
            for (com.provenmap.kin.extension.RuntimeExtension e : extensions) e.started(runtime);
        }
    }
}
