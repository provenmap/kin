package com.provenmap.durableagents.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.approval.ApprovalRule;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * One agent: a single LLM task with a fixed purpose. Definitions are code, registered on every node;
 * they are not persisted. Each turn records the agent version it ran with.
 *
 * <pre>{@code
 * AgentDefinition.builder("customer-service", "1")
 *     .purpose("Handles returns and refunds")
 *     .prompt("cs-prompt", "1", "You are a customer service agent ...")
 *     .tool("lookup_order")
 *     .tool("issue_refund", ApprovalRule.above("args.amount > limits.refundLimit", "finance"))
 *     .model("openai:gpt-4o-mini", "ollama:llama3.2")
 *     .build();
 * }</pre>
 */
public record AgentDefinition(String type, String version, String purpose, PromptTemplate prompt,
                              List<ToolGrant> tools, JsonNode outputSchema, ModelChoice model, Budget budget,
                              MemoryPolicy memory, RetryPolicy modelRetries, RetryPolicy toolRetries,
                              int maxModelCallsPerTurn, int outputRetries, Duration modelTimeout,
                              Duration toolTimeout, List<Guardrail> guardrails,
                              List<com.provenmap.durableagents.participant.Capability> capabilities,
                              List<AgentCall> agentCalls, JsonNode inputSchema, boolean sequentialTools,
                              List<String> profiles, List<com.provenmap.durableagents.skill.SkillRef> skills,
                              List<com.provenmap.durableagents.hook.AgentHook> hooks,
                              List<com.provenmap.durableagents.skill.InstructionSection> sections,
                              List<com.provenmap.durableagents.skill.ResolvedSkill> resolvedSkills,
                              java.util.Map<String, String> origins) {

    public AgentDefinition {
        tools = List.copyOf(tools);
        guardrails = List.copyOf(guardrails);
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        agentCalls = agentCalls == null ? List.of() : List.copyOf(agentCalls);
        profiles = profiles == null ? List.of() : List.copyOf(profiles);
        skills = skills == null ? List.of() : List.copyOf(skills);
        hooks = hooks == null ? List.of() : List.copyOf(hooks);
        sections = sections == null ? List.of() : List.copyOf(sections);
        resolvedSkills = resolvedSkills == null ? List.of() : List.copyOf(resolvedSkills);
        origins = origins == null ? java.util.Map.of() : java.util.Map.copyOf(origins);
    }

    /** True when the definition uses profiles or skills, so it must be resolved before it runs. */
    public boolean needsResolving() {
        return !profiles.isEmpty() || !skills.isEmpty();
    }

    /** The skills in use, as {@code id@version}. */
    public List<String> skillSet() {
        return resolvedSkills.stream().map(com.provenmap.durableagents.skill.ResolvedSkill::label).toList();
    }

    /** A copy with what resolution computed; the resolver uses it. */
    public AgentDefinition resolvedAs(PromptTemplate p, List<ToolGrant> t, ModelChoice m, Budget b, MemoryPolicy mem,
                                      List<Guardrail> g, List<com.provenmap.durableagents.participant.Capability> caps,
                                      List<AgentCall> calls, List<com.provenmap.durableagents.hook.AgentHook> h,
                                      List<com.provenmap.durableagents.skill.InstructionSection> secs,
                                      List<com.provenmap.durableagents.skill.ResolvedSkill> rs, java.util.Map<String, String> o) {
        return new AgentDefinition(type, version, purpose, p, t, outputSchema, m, b, mem, modelRetries, toolRetries,
                maxModelCallsPerTurn, outputRetries, modelTimeout, toolTimeout, g, caps, calls, inputSchema,
                sequentialTools, profiles, skills, h, secs, rs, o);
    }

    public Optional<ToolGrant> grant(String tool) {
        return tools.stream().filter(g -> g.tool().equals(tool)).findFirst();
    }

    /** The agent call the model sees as the tool {@code toolName}, if this agent has one. */
    public Optional<AgentCall> agentCall(String toolName) {
        return agentCalls.stream().filter(c -> c.name().equals(toolName)).findFirst();
    }

    public boolean hasCapability(String name) {
        return capabilities.stream().anyMatch(c -> c.name().equals(name));
    }

    public static Builder builder(String type, String version) {
        return new Builder(type, version);
    }

    public static final class Builder {
        private final String type;
        private final String version;
        private String purpose = "";
        private PromptTemplate prompt;
        private final List<ToolGrant> tools = new ArrayList<>();
        private JsonNode outputSchema;
        private ModelChoice model;
        private Budget budget = Budget.UNLIMITED;
        private MemoryPolicy memory = MemoryPolicy.KEEP_ALL;
        private RetryPolicy modelRetries = RetryPolicy.DEFAULT;
        private RetryPolicy toolRetries = RetryPolicy.DEFAULT;
        private int maxModelCallsPerTurn = 12;
        private int outputRetries = 2;
        private Duration modelTimeout = Duration.ofSeconds(120);
        private Duration toolTimeout = Duration.ofSeconds(30);
        private final List<Guardrail> guardrails = new ArrayList<>();
        private final List<com.provenmap.durableagents.participant.Capability> capabilities = new ArrayList<>();
        private final List<AgentCall> agentCalls = new ArrayList<>();
        private JsonNode inputSchema;
        private boolean sequentialTools = false;
        private final List<String> profiles = new ArrayList<>();
        private final List<com.provenmap.durableagents.skill.SkillRef> skills = new ArrayList<>();
        private final List<com.provenmap.durableagents.hook.AgentHook> hooks = new ArrayList<>();

        private Builder(String type, String version) {
            if (type == null || type.isBlank() || type.contains("|")) {
                throw new IllegalArgumentException("Agent type must be non-empty and contain no '|'");
            }
            this.type = type;
            this.version = version;
        }

        public Builder purpose(String p) { this.purpose = p; return this; }

        public Builder prompt(String id, String promptVersion, String text) {
            this.prompt = new PromptTemplate(id, promptVersion, text);
            return this;
        }

        public Builder prompt(PromptTemplate p) { this.prompt = p; return this; }

        /** A tool that runs without approval (read-only tools never need one). */
        public Builder tool(String name) { return tool(name, ApprovalRule.never()); }

        public Builder tool(String name, ApprovalRule rule) {
            tools.add(new ToolGrant(name, null, rule));
            return this;
        }

        public Builder tool(ToolGrant grant) { tools.add(grant); return this; }

        public Builder outputSchema(JsonNode schema) { this.outputSchema = schema; return this; }

        /** Lets this agent call another agent as a tool. */
        public Builder agent(String agentType) { return agent(AgentCall.to(agentType)); }

        public Builder agent(AgentCall call) {
            if (call.agentType() == null && call.capability() == null) {
                throw new IllegalArgumentException("An agent call needs an agent type or a capability");
            }
            if (agentCalls.stream().anyMatch(c -> c.name().equals(call.name()))) {
                throw new IllegalArgumentException("Agent " + type + " already has a tool named " + call.name());
            }
            agentCalls.add(call);
            return this;
        }

        /**
         * The JSON Schema of the input this agent expects when another agent calls it. Without one, callers send
         * {@code {"request": "..."}}.
         */
        public Builder inputSchema(JsonNode schema) { this.inputSchema = schema; return this; }

        /**
         * Extends a profile, by {@code id} or {@code id@version}. Profiles are applied in the order given, after their
         * own parents; this definition is applied last.
         */
        public Builder extend(String profile) { profiles.add(profile); return this; }

        /** Adds a registered skill, at its latest version and default settings. */
        public Builder skill(String id) { skills.add(com.provenmap.durableagents.skill.SkillRef.of(id)); return this; }

        public Builder skill(com.provenmap.durableagents.skill.SkillRef ref) { skills.add(ref); return this; }

        /** Adds a hook that runs at the points it names, after the hooks of profiles and skills. */
        public Builder hook(com.provenmap.durableagents.hook.AgentHook h) { hooks.add(h); return this; }

        /** Runs the tool calls of one model reply one at a time, in order, instead of all at once. */
        public Builder sequentialTools() { this.sequentialTools = true; return this; }

        public Builder outputType(Class<?> recordType) {
            this.outputSchema = com.provenmap.durableagents.json.JsonSchemas.forType(recordType);
            return this;
        }

        public Builder model(String primary) { return model(primary, null); }

        public Builder model(String primary, String fallback) {
            this.model = new ModelChoice(primary, fallback);
            return this;
        }

        public Builder budget(Budget b) { this.budget = b; return this; }

        public Builder memory(MemoryPolicy m) { this.memory = m; return this; }

        public Builder modelRetries(RetryPolicy r) { this.modelRetries = r; return this; }

        public Builder toolRetries(RetryPolicy r) { this.toolRetries = r; return this; }

        public Builder maxModelCallsPerTurn(int n) { this.maxModelCallsPerTurn = n; return this; }

        public Builder outputRetries(int n) { this.outputRetries = n; return this; }

        public Builder modelTimeout(Duration d) { this.modelTimeout = d; return this; }

        public Builder toolTimeout(Duration d) { this.toolTimeout = d; return this; }

        public Builder guardrail(Guardrail g) { guardrails.add(g); return this; }

        /**
         * Lets workflows assign task nodes with this capability to the agent. The agent is registered in the
         * directory at startup; the assignment policy decides when an agent may be chosen.
         */
        public Builder capability(String name) { capabilities.add(com.provenmap.durableagents.participant.Capability.of(name)); return this; }

        public Builder capability(com.provenmap.durableagents.participant.Capability c) { capabilities.add(c); return this; }

        public AgentDefinition build() {
            if (profiles.isEmpty() && prompt == null) throw new IllegalStateException("Agent " + type + " needs a prompt");
            if (profiles.isEmpty() && model == null) throw new IllegalStateException("Agent " + type + " needs a model");
            return new AgentDefinition(type, version, purpose, prompt, tools, outputSchema, model, budget, memory,
                    modelRetries, toolRetries, maxModelCallsPerTurn, outputRetries, modelTimeout, toolTimeout,
                    guardrails, capabilities, agentCalls, inputSchema, sequentialTools, profiles, skills, hooks,
                    List.of(), List.of(), java.util.Map.of());
        }
    }
}
