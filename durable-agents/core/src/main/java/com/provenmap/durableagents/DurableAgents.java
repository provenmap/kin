package com.provenmap.durableagents;

import com.provenmap.durableagents.activity.ActivityFeed;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.AgentRegistry;
import com.provenmap.durableagents.agent.internal.AgentControlCache;
import com.provenmap.durableagents.agent.internal.AgentControlEntity;
import com.provenmap.durableagents.agent.internal.AgentSessionEntity;
import com.provenmap.durableagents.agent.internal.BudgetEntity;
import com.provenmap.durableagents.agent.internal.SessionCommand;
import com.provenmap.durableagents.approval.ApprovalPolicy;
import com.provenmap.durableagents.expr.ExpressionEngine;
import com.provenmap.durableagents.expr.JsonataExpressionEngine;
import com.provenmap.durableagents.inbox.InboxIndexEntity;
import com.provenmap.durableagents.inbox.TaskEntity;
import com.provenmap.durableagents.inbox.TaskInboxEntity;
import com.provenmap.durableagents.participant.internal.DirectoryEntity;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.PriceTable;
import com.provenmap.durableagents.payload.InMemoryPayloadStore;
import com.provenmap.durableagents.payload.PayloadStore;
import com.provenmap.durableagents.replay.Replay;
import com.provenmap.durableagents.telemetry.Telemetry;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.workflow.ExternalTaskHandler;
import com.provenmap.durableagents.workflow.internal.EventWaitEntity;
import com.provenmap.durableagents.workflow.internal.SpecEntity;
import com.provenmap.durableagents.workflow.internal.WorkflowCommand;
import com.provenmap.durableagents.workflow.internal.WorkflowEntity;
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
 * The Durable Agents runtime on one node. Build it on every node of the cluster with the same agents, tools and handlers.
 *
 * <pre>{@code
 * DurableAgents runtime = DurableAgents.builder(system)
 *     .modelGateway(gateway)
 *     .payloadStore(store)
 *     .tools(tools)
 *     .agent(customerService)
 *     .start();
 * TurnResult r = runtime.agents().ask("customer-service", "session-1", "Where is my order?").toCompletableFuture().join();
 * }</pre>
 */
public final class DurableAgents {

    private final Services services;
    private final Agents agents;
    private final Workflows workflows;
    private final Tasks tasks;
    private final Directory directory;
    private final Replay replay;
    private final java.util.List<com.provenmap.durableagents.extension.RuntimeExtension> extensions;
    private final com.provenmap.durableagents.extension.ExtensionCheck extensionCheck;

    private DurableAgents(Services services, java.util.List<com.provenmap.durableagents.extension.RuntimeExtension> extensions,
                          com.provenmap.durableagents.extension.ExtensionCheck extensionCheck) {
        this.services = services;
        this.agents = new Agents(services);
        this.workflows = new Workflows(services);
        this.tasks = new Tasks(services);
        this.directory = new Directory(services);
        this.replay = new Replay(services);
        this.extensions = java.util.List.copyOf(extensions);
        this.extensionCheck = extensionCheck;
    }

    /**
     * Other cluster nodes that run different extensions from this one, with theirs. It should be empty: every node
     * must add the same extensions, or sessions on some nodes run without them. A difference is also logged as an
     * error and put on the activity feed as {@code ExtensionsDiffer}.
     */
    public java.util.Map<String, java.util.List<String>> extensionDifferences() {
        return extensionCheck.differences();
    }

    /** The registered extension of this type, such as the governance module's. */
    public <T extends com.provenmap.durableagents.extension.RuntimeExtension> java.util.Optional<T> extension(Class<T> type) {
        return extensions.stream().filter(type::isInstance).map(type::cast).findFirst();
    }

    public static Builder builder(ActorSystem<?> system) {
        return new Builder(system);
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
    public com.provenmap.durableagents.skill.SkillRegistry skills() {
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
        private final AgentRegistry agents = new AgentRegistry();
        private final java.util.List<AgentDefinition> definitions = new java.util.ArrayList<>();
        private final com.provenmap.durableagents.skill.SkillRegistry skills = new com.provenmap.durableagents.skill.SkillRegistry();
        private ToolRegistry tools = new ToolRegistry();
        private ModelGateway models;
        private PriceTable prices = PriceTable.free();
        private PayloadStore payloads;
        private ApprovalPolicy approvals = ApprovalPolicy.DECLARED;
        private ExpressionEngine expressions = new JsonataExpressionEngine();
        private DurableAgentsListener listener = DurableAgentsListener.NONE;
        private Telemetry telemetry;
        private Clock clock = Clock.systemUTC();
        private final Map<String, ExternalTaskHandler> external = new HashMap<>();
        private Duration idleTimeout;
        private Duration askTimeout;
        private String role;
        private boolean joinSelf = false;
        private com.provenmap.durableagents.participant.PersonDirectory people = com.provenmap.durableagents.participant.PersonDirectory.NONE;
        private com.provenmap.durableagents.participant.AssignmentPolicy assignmentPolicy = com.provenmap.durableagents.participant.AssignmentPolicy.AS_DECLARED;
        private final java.util.List<com.provenmap.durableagents.trigger.Trigger> triggers = new java.util.ArrayList<>();
        private final java.util.List<com.provenmap.durableagents.trigger.EventSource> eventSources = new java.util.ArrayList<>();
        private final java.util.List<Services.Fleet> fleets = new java.util.ArrayList<>();
        private final java.util.List<com.provenmap.durableagents.extension.RuntimeExtension> extensions = new java.util.ArrayList<>();

        private Builder(ActorSystem<?> system) {
            this.system = system;
        }

        /**
         * Adds an add-on module, such as governance ({@code Governance.extension()} in
         * {@code durable-agents-governance}). Every node of a cluster must add the same extensions.
         */
        public Builder extension(com.provenmap.durableagents.extension.RuntimeExtension extension) {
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
        public Builder skill(com.provenmap.durableagents.skill.Skill skill) {
            skills.register(skill);
            return this;
        }

        /** Registers a profile version that agents and other profiles can extend. */
        public Builder profile(com.provenmap.durableagents.skill.AgentProfile profile) {
            skills.register(profile);
            return this;
        }

        public Builder prompt(com.provenmap.durableagents.agent.PromptTemplate p) {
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

        public Builder listener(DurableAgentsListener l) {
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
        public Builder people(com.provenmap.durableagents.participant.PersonDirectory directory) {
            this.people = directory;
            return this;
        }

        /** Which kinds of participant may take each task node's task, read at assignment time. */
        public Builder assignmentPolicy(com.provenmap.durableagents.participant.AssignmentPolicy policy) {
            this.assignmentPolicy = policy;
            return this;
        }

        /** Starts a workflow or a session on an event or a schedule. Register the same triggers on every node. */
        public Builder trigger(com.provenmap.durableagents.trigger.Trigger t) {
            triggers.add(t);
            return this;
        }

        /** A durable source of domain events, started once this node's runtime is up. */
        public Builder eventSource(com.provenmap.durableagents.trigger.EventSource source) {
            eventSources.add(source);
            return this;
        }

        /**
         * Robots of one type, reached through a connector. Each robot gets an entity and is registered in the
         * directory with its capabilities, so task nodes with {@code kinds: ["robot"]} can choose it.
         */
        public <S, R> Builder fleet(com.provenmap.durableagents.robot.RobotType<S, R> type, com.provenmap.durableagents.robot.FleetConnector<R> connector) {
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
            com.provenmap.durableagents.robot.FleetConnector<R> c = (com.provenmap.durableagents.robot.FleetConnector<R>) f.connector();
            for (com.provenmap.durableagents.robot.RobotInfo r : c.robots()) {
                svc.addRobot(r.id(), f);
                sharding.entityRefFor(DirectoryEntity.TYPE_KEY, "robot").tell(new DirectoryEntity.Register(
                        new com.provenmap.durableagents.participant.Registration(com.provenmap.durableagents.participant.ParticipantId.robot(r.id()),
                                r.capabilities(), r.location(), true), svc.system.ignoreRef()));
            }
            c.subscribe(new com.provenmap.durableagents.robot.FleetConnector.Listener<R>() {
                @Override
                public void onReport(String robotId, R report) {
                    sharding.entityRefFor(com.provenmap.durableagents.robot.internal.RobotEntity.TYPE_KEY, robotId)
                            .tell(new com.provenmap.durableagents.robot.internal.RobotEntity.Report(com.provenmap.durableagents.json.Json.toJson(report)));
                }

                @Override
                public void onConnection(String robotId, boolean online) {
                    sharding.entityRefFor(com.provenmap.durableagents.robot.internal.RobotEntity.TYPE_KEY, robotId)
                            .tell(new com.provenmap.durableagents.robot.internal.RobotEntity.Connection(online));
                }
            });
        }

        public DurableAgents start() {
            if (models == null) throw new IllegalStateException("A model gateway is required");
            var config = system.settings().config();
            Duration idle = idleTimeout != null ? idleTimeout : config.getDuration("durable-agents.session-idle-timeout");
            Duration ask = askTimeout != null ? askTimeout : config.getDuration("durable-agents.ask-timeout");
            boolean crash = config.getBoolean("durable-agents.allow-simulated-crash");
            if (joinSelf) {
                Cluster cluster = Cluster.get(system);
                if (cluster.selfMember().status() == MemberStatus.removed()
                        || cluster.selfMember().status() != MemberStatus.up()) {
                    cluster.manager().tell(Join.create(cluster.selfMember().address()));
                }
            }
            // Resolve every agent version against its profiles and skills; any conflict stops the start.
            for (AgentDefinition def : definitions) {
                agents.register(com.provenmap.durableagents.skill.DefinitionResolver.resolve(def, skills));
            }
            ActivityFeed activity = new ActivityFeed(system);
            AgentControlCache control = new AgentControlCache(system);
            com.provenmap.durableagents.extension.RuntimeOverrides overrides = com.provenmap.durableagents.extension.RuntimeOverrides.all(
                    extensions.stream().map(com.provenmap.durableagents.extension.RuntimeExtension::overrides).toList());
            Services svc = new Services(system, agents, tools, models, prices,
                    payloads != null ? payloads : new InMemoryPayloadStore(), approvals, expressions, listener, activity,
                    telemetry != null ? telemetry : new Telemetry(), control, clock, external, idle, ask, crash, people,
                    assignmentPolicy, new com.provenmap.durableagents.trigger.internal.Triggers(triggers), skills, overrides);

            ClusterSharding sharding = ClusterSharding.get(system);
            ClusterShardingSettings remember = ClusterShardingSettings.create(system).withRememberEntities(true)
                    .withRememberEntitiesStoreMode(ClusterShardingSettings.rememberEntitiesStoreModeEventSourced());
            Entity<SessionCommand, ?> sessions = Entity.of(AgentSessionEntity.TYPE_KEY, ec -> AgentSessionEntity.create(ec, svc))
                    .withSettings(remember);
            Entity<WorkflowCommand, ?> workflows = Entity.of(WorkflowEntity.TYPE_KEY, ec -> WorkflowEntity.create(ec, svc))
                    .withSettings(remember);
            Entity<BudgetEntity.Command, ?> budgets = Entity.of(BudgetEntity.TYPE_KEY, ec -> BudgetEntity.create(ec.getEntityId()));
            Entity<AgentControlEntity.Command, ?> controls = Entity.of(AgentControlEntity.TYPE_KEY,
                    ec -> AgentControlEntity.create(ec.getEntityId(), control::publish, activity));
            Entity<TaskInboxEntity.Command, ?> inbox = Entity.of(TaskInboxEntity.TYPE_KEY, ec -> TaskInboxEntity.create(ec.getEntityId()));
            Entity<TaskEntity.Command, ?> taskEntities = Entity.of(TaskEntity.TYPE_KEY, ec -> TaskEntity.create(ec.getEntityId(), svc));
            Entity<InboxIndexEntity.Command, ?> inboxIndex = Entity.of(InboxIndexEntity.TYPE_KEY, ec -> InboxIndexEntity.create(ec.getEntityId()));
            Entity<DirectoryEntity.Command, ?> directories = Entity.of(DirectoryEntity.TYPE_KEY, ec -> DirectoryEntity.create(ec.getEntityId()));
            Entity<com.provenmap.durableagents.trigger.internal.ScheduleEntity.Command, ?> schedules = Entity.of(
                    com.provenmap.durableagents.trigger.internal.ScheduleEntity.TYPE_KEY,
                    ec -> com.provenmap.durableagents.trigger.internal.ScheduleEntity.create(ec.getEntityId(), svc)).withSettings(remember);
            Entity<com.provenmap.durableagents.robot.internal.RobotEntity.Command, ?> robots = Entity.of(
                    com.provenmap.durableagents.robot.internal.RobotEntity.TYPE_KEY,
                    ec -> com.provenmap.durableagents.robot.internal.RobotEntity.create(ec.getEntityId(), svc));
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
            com.provenmap.durableagents.extension.ExtensionContext ectx = new com.provenmap.durableagents.extension.ExtensionContext(system, sharding,
                    activity, ask, remember, role);
            for (com.provenmap.durableagents.extension.RuntimeExtension e : extensions) e.start(ectx);

            // Fill this node's copy of each agent type's operator status.
            for (String type : agents.types()) {
                sharding.entityRefFor(AgentControlEntity.TYPE_KEY, type)
                        .<AgentControlEntity.Status>ask(AgentControlEntity.GetStatus::new, ask)
                        .thenAccept(control::put);
            }
            // Register people and agents that declare capabilities. Registering again is a no-op.
            for (com.provenmap.durableagents.participant.Person p : people.all()) {
                sharding.entityRefFor(DirectoryEntity.TYPE_KEY, "person").tell(new DirectoryEntity.Register(p.registration(),
                        system.ignoreRef()));
            }
            for (String type : agents.types()) {
                AgentDefinition def = agents.latest(type).orElse(null);
                if (def == null || def.capabilities().isEmpty()) continue;
                sharding.entityRefFor(DirectoryEntity.TYPE_KEY, "agent").tell(new DirectoryEntity.Register(
                        new com.provenmap.durableagents.participant.Registration(com.provenmap.durableagents.participant.ParticipantId.agent(type),
                                def.capabilities(), null, true), system.ignoreRef()));
            }
            for (com.provenmap.durableagents.trigger.Trigger t : triggers) {
                if (t.kind() == com.provenmap.durableagents.trigger.Trigger.Kind.SCHEDULE) {
                    sharding.entityRefFor(com.provenmap.durableagents.trigger.internal.ScheduleEntity.TYPE_KEY, t.name())
                            .tell(new com.provenmap.durableagents.trigger.internal.ScheduleEntity.Wake());
                }
            }
            for (Services.Fleet f : fleets) startFleet(sharding, svc, f);
            DurableAgents runtime = new DurableAgents(svc, extensions,
                    new com.provenmap.durableagents.extension.ExtensionCheck(system, activity, extensions));
            for (com.provenmap.durableagents.trigger.EventSource src : eventSources) {
                src.start((type, key, payload) -> runtime.workflows().publishEvent(type, key, payload));
            }
            for (com.provenmap.durableagents.extension.RuntimeExtension e : extensions) e.started(runtime);
            return runtime;
        }
    }
}
