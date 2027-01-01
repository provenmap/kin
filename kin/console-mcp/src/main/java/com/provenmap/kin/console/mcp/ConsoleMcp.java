package com.provenmap.kin.console.mcp;

import com.provenmap.kin.Kin;
import com.provenmap.kin.console.Console;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.mcp.McpHttpEndpoint;
import com.provenmap.kin.mcp.McpPrincipal;
import com.provenmap.kin.mcp.McpServer;
import com.provenmap.kin.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The console's views and controls as MCP tools.
 *
 * <pre>{@code
 * Console console = Console.builder(runtime, auth).build();
 * ConsoleMcp.builder(runtime, console).build()
 *         .endpoint(token -> principalOf(token))
 *         .bind(runtime.system(), "127.0.0.1", 8093);
 * }</pre>
 *
 * <p>Every call acts as the {@link Principal} the {@link ConsoleMcpAuthorizer} returns and goes through
 * {@link Governance}: the same role checks as the console, and an audit entry whose {@code via} is {@code mcp}. A
 * caller is offered only the tools of the groups that are on and that one of their roles could use.
 *
 * <p>The tools are grouped, and only some groups are on to begin with; see {@link Group}. The tools are not
 * registered with the runtime, so no agent can be given them. Tool arguments, results and task details are left
 * out of the answers unless {@link Builder#payloads(boolean)} turns them on, since they can hold personal data and
 * an MCP client passes what it reads to a model.
 */
public final class ConsoleMcp {

    /** The value of {@code via} on the audit entries of actions taken through this module. */
    public static final String VIA = "mcp";

    /** A set of tools that is turned on or off together. */
    public enum Group {
        /** Read what the console shows: approvals, agents, policy, workflows, instances, participants, audit. On. */
        READ(true),
        /**
         * Actions that can be undone by their opposite: pause and resume agents, sessions, robots and triggers;
         * run a trigger now; retry a workflow step. On.
         */
        CONTROL(true),
        /**
         * Propose a policy change, which waits for a second person's review whatever it changes, and withdraw
         * one's own proposal. On.
         */
        PROPOSE_POLICY(true),
        /** Claim, decide, decline, delegate and reassign tasks and approvals that wait for a person. Off. */
        DECIDE_TASKS(false),
        /** Cancel a turn or a workflow instance, and skip a workflow step. Off. */
        CANCEL_AND_SKIP(false),
        /**
         * Change or revert the policy at once, review someone's proposal, set a rollout and roll an agent back to
         * another version. Off.
         */
        CHANGE_POLICY(false),
        /** Publish a workflow spec. Off. */
        PUBLISH_WORKFLOWS(false),
        /** Erase a data subject's payloads, and see what that would delete. Off. */
        ERASE(false);

        private final boolean onByDefault;

        Group(boolean onByDefault) {
            this.onByDefault = onByDefault;
        }

        public boolean onByDefault() {
            return onByDefault;
        }
    }

    public static Builder builder(Kin runtime, Console console) {
        return new Builder(runtime, console);
    }

    public static final class Builder {
        private final Kin runtime;
        private final Console console;
        private final EnumSet<Group> groups = EnumSet.noneOf(Group.class);
        private boolean payloads;
        private String name = "kin-console";

        private Builder(Kin runtime, Console console) {
            this.runtime = runtime;
            this.console = console;
            for (Group g : Group.values()) if (g.onByDefault()) groups.add(g);
        }

        /** Turns groups on, in addition to those already on. */
        public Builder enable(Group... on) {
            groups.addAll(List.of(on));
            return this;
        }

        /** Turns groups off. */
        public Builder disable(Group... off) {
            groups.removeAll(List.of(off));
            return this;
        }

        /**
         * Include tool arguments, results and task details in the answers. Off by default. They can hold personal
         * data, and whatever a tool returns is sent on to the model the MCP client uses.
         */
        public Builder payloads(boolean on) {
            this.payloads = on;
            return this;
        }

        /** The server name given to clients. Default {@code kin-console}. */
        public Builder name(String n) {
            this.name = n;
            return this;
        }

        public ConsoleMcp build() {
            return new ConsoleMcp(this);
        }
    }

    private final Set<Group> groups;
    private final String name;
    private final String version;
    private final List<ConsoleMcpTools.Def> tools;

    private ConsoleMcp(Builder b) {
        this.groups = Set.copyOf(b.groups);
        this.name = b.name;
        String v = ConsoleMcp.class.getPackage().getImplementationVersion();
        this.version = v == null ? "dev" : v;
        List<ConsoleMcpTools.Def> on = new ArrayList<>();
        for (ConsoleMcpTools.Def d : new ConsoleMcpTools(Governance.of(b.runtime),
                b.console.operations().withPayloads(b.payloads)).all()) {
            if (groups.contains(d.group())) on.add(d);
        }
        this.tools = List.copyOf(on);
    }

    /** The groups that are on. */
    public Set<Group> groups() {
        return groups;
    }

    /** The names of the tools of the groups that are on. A caller is offered those their roles could use. */
    public List<String> toolNames() {
        return tools.stream().map(ConsoleMcpTools.Def::name).toList();
    }

    /**
     * An MCP server that acts as {@code principal}: it offers the tools of the groups that are on and that one of
     * the principal's roles could use, and every call is made, checked and audited as that principal. For
     * {@link com.provenmap.kin.mcp.McpStdioServer}, or a transport of your own; {@link #endpoint} does this for HTTP.
     */
    public McpServer serverFor(Principal principal) {
        Principal who = principal.via(VIA);
        ToolRegistry registry = new ToolRegistry();
        List<String> names = new ArrayList<>();
        for (ConsoleMcpTools.Def d : tools) {
            if (!who.has(d.role())) continue;
            registry.register(d.bind(who));
            names.add(d.name());
        }
        return new McpServer(registry, names, name, version);
    }

    /**
     * The tools over MCP's streamable HTTP transport at {@code /mcp}. Serve it with
     * {@link McpHttpEndpoint#bind}, or mount {@link McpHttpEndpoint#route()} in the application's own server;
     * beside the console's route, put it first, because the console's route answers every path.
     */
    public McpHttpEndpoint endpoint(ConsoleMcpAuthorizer authorizer) {
        return McpHttpEndpoint.perCaller(token -> authorizer.authorize(token)
                .map(p -> new McpHttpEndpoint.Caller(serverFor(p), new McpPrincipal(p.id(), Set.of()))));
    }
}
