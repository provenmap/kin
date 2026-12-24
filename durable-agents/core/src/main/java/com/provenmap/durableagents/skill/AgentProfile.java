package com.provenmap.durableagents.skill;

import com.provenmap.durableagents.agent.AgentCall;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.agent.Guardrail;
import com.provenmap.durableagents.agent.MemoryPolicy;
import com.provenmap.durableagents.agent.ModelChoice;
import com.provenmap.durableagents.agent.PromptTemplate;
import com.provenmap.durableagents.agent.ToolGrant;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.hook.AgentHook;
import com.provenmap.durableagents.participant.Capability;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A reusable set of anything an agent definition can hold. Agents and other profiles extend profiles; the more
 * specific level wins, within the rules in {@link DefinitionResolver}.
 *
 * <pre>{@code
 * AgentProfile.builder("customer-facing", "2")
 *     .skill(SkillRef.of("pii-redaction").asRequired())
 *     .budget(Budget.unlimited().perSession(40_000, "0.50"))
 *     .build();
 * }</pre>
 *
 * @param parents    profiles this one extends, as {@code id} or {@code id@version}
 * @param loosenable tools whose approval rule a more specific level may make less strict
 * @param pinned     fields more specific levels can't change: {@code model}, {@code memory}
 */
public record AgentProfile(String id, String version, List<String> parents, PromptTemplate prompt,
                           List<InstructionSection> instructions, List<SkillRef> skills, List<ToolGrant> tools,
                           Set<String> loosenable, List<AgentCall> agentCalls, List<AgentHook> hooks,
                           List<Guardrail> guardrails, Budget budget, ModelChoice model, MemoryPolicy memory,
                           Set<String> pinned, List<Capability> capabilities) {

    public AgentProfile {
        parents = List.copyOf(parents);
        instructions = List.copyOf(instructions);
        skills = List.copyOf(skills);
        tools = List.copyOf(tools);
        loosenable = Set.copyOf(loosenable);
        agentCalls = List.copyOf(agentCalls);
        hooks = List.copyOf(hooks);
        guardrails = List.copyOf(guardrails);
        pinned = Set.copyOf(pinned);
        capabilities = List.copyOf(capabilities);
    }

    public static Builder builder(String id, String version) {
        return new Builder(id, version);
    }

    public static final class Builder {
        private final String id;
        private final String version;
        private final List<String> parents = new ArrayList<>();
        private PromptTemplate prompt;
        private final List<InstructionSection> instructions = new ArrayList<>();
        private final List<SkillRef> skills = new ArrayList<>();
        private final List<ToolGrant> tools = new ArrayList<>();
        private final Set<String> loosenable = new LinkedHashSet<>();
        private final List<AgentCall> agentCalls = new ArrayList<>();
        private final List<AgentHook> hooks = new ArrayList<>();
        private final List<Guardrail> guardrails = new ArrayList<>();
        private Budget budget;
        private ModelChoice model;
        private MemoryPolicy memory;
        private final Set<String> pinned = new LinkedHashSet<>();
        private final List<Capability> capabilities = new ArrayList<>();

        private Builder(String id, String version) {
            this.id = id;
            this.version = version == null ? "1" : version;
        }

        public Builder extend(String parent) { parents.add(parent); return this; }

        public Builder prompt(String promptId, String promptVersion, String text) {
            this.prompt = new PromptTemplate(promptId, promptVersion, text);
            return this;
        }

        public Builder instructions(String sectionId, String text) {
            instructions.add(InstructionSection.of(sectionId, text));
            return this;
        }

        public Builder skill(String skillId) { skills.add(SkillRef.of(skillId)); return this; }

        public Builder skill(SkillRef ref) { skills.add(ref); return this; }

        public Builder tool(String name) { return tool(name, ApprovalRule.never()); }

        public Builder tool(String name, ApprovalRule rule) { tools.add(new ToolGrant(name, null, rule)); return this; }

        /** More specific levels may make this tool's approval rule less strict. */
        public Builder allowLoosening(String tool) { loosenable.add(tool); return this; }

        public Builder agent(AgentCall call) { agentCalls.add(call); return this; }

        public Builder hook(AgentHook h) { hooks.add(h); return this; }

        public Builder guardrail(Guardrail g) { guardrails.add(g); return this; }

        public Builder budget(Budget b) { this.budget = b; return this; }

        public Builder model(String primary, String fallback) { this.model = new ModelChoice(primary, fallback); return this; }

        public Builder memory(MemoryPolicy m) { this.memory = m; return this; }

        /** Stops more specific levels from changing {@code model} or {@code memory}. */
        public Builder pin(String field) { pinned.add(field); return this; }

        public Builder capability(String name) { capabilities.add(Capability.of(name)); return this; }

        public AgentProfile build() {
            return new AgentProfile(id, version, parents, prompt, instructions, skills, tools, loosenable, agentCalls,
                    hooks, guardrails, budget, model, memory, pinned, capabilities);
        }
    }
}
