package io.durableagents;

import io.durableagents.activity.ActivityFeed;
import io.durableagents.agent.AgentDefinition;
import io.durableagents.agent.AgentRegistry;
import io.durableagents.agent.internal.AgentControlCache;
import io.durableagents.agent.internal.AgentControlEntity;
import io.durableagents.agent.internal.AgentSessionEntity;
import io.durableagents.agent.internal.BudgetEntity;
import io.durableagents.agent.internal.SessionCommand;
import io.durableagents.approval.ApprovalPolicy;
import io.durableagents.expr.ExpressionEngine;
import io.durableagents.expr.JsonataExpressionEngine;
import io.durableagents.inbox.TaskInboxEntity;
import io.durableagents.internal.Services;
import io.durableagents.model.ModelGateway;
import io.durableagents.model.PriceTable;
import io.durableagents.payload.InMemoryPayloadStore;
import io.durableagents.payload.PayloadStore;
import io.durableagents.replay.Replay;
import io.durableagents.telemetry.Telemetry;
import io.durableagents.tool.ToolRegistry;
import io.durableagents.workflow.ExternalTaskHandler;
import io.durableagents.workflow.internal.EventWaitEntity;
import io.durableagents.workflow.internal.SpecEntity;
import io.durableagents.workflow.internal.WorkflowCommand;
import io.durableagents.workflow.internal.WorkflowEntity;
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
    private final Replay replay;

    private DurableAgents(Services services) {
        this.services = services;
        this.agents = new Agents(services);
        this.workflows = new Workflows(services);
        this.tasks = new Tasks(services);
        this.replay = new Replay(services);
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

    public Replay replay() {
        return replay;
    }

    public ActivityFeed activity() {
        return services.activity;
    }

    public AgentRegistry registry() {
        return services.agents;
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

        private Builder(ActorSystem<?> system) {
            this.system = system;
        }

        public Builder agent(AgentDefinition def) {
            agents.register(def);
            return this;
        }

        public Builder prompt(io.durableagents.agent.PromptTemplate p) {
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
            ActivityFeed activity = new ActivityFeed(system);
            AgentControlCache control = new AgentControlCache(system);
            Services svc = new Services(system, agents, tools, models, prices,
                    payloads != null ? payloads : new InMemoryPayloadStore(), approvals, expressions, listener, activity,
                    telemetry != null ? telemetry : new Telemetry(), control, clock, external, idle, ask, crash);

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
            Entity<SpecEntity.Command, ?> specs = Entity.of(SpecEntity.TYPE_KEY, ec -> SpecEntity.create(ec.getEntityId()));
            Entity<EventWaitEntity.Command, ?> waits = Entity.of(EventWaitEntity.TYPE_KEY, ec -> EventWaitEntity.create(ec.getEntityId()));
            if (role != null) {
                sessions = sessions.withRole(role);
                workflows = workflows.withRole(role);
                budgets = budgets.withRole(role);
                controls = controls.withRole(role);
                inbox = inbox.withRole(role);
                specs = specs.withRole(role);
                waits = waits.withRole(role);
            }
            sharding.init(sessions);
            sharding.init(workflows);
            sharding.init(budgets);
            sharding.init(controls);
            sharding.init(inbox);
            sharding.init(specs);
            sharding.init(waits);

            // Fill this node's copy of each agent type's operator status.
            for (String type : agents.types()) {
                sharding.entityRefFor(AgentControlEntity.TYPE_KEY, type)
                        .<AgentControlEntity.Status>ask(AgentControlEntity.GetStatus::new, ask)
                        .thenAccept(control::put);
            }
            return new DurableAgents(svc);
        }
    }
}
