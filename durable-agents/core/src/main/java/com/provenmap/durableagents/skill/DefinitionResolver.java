package com.provenmap.durableagents.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.agent.AgentCall;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.agent.Guardrail;
import com.provenmap.durableagents.agent.MemoryPolicy;
import com.provenmap.durableagents.agent.ModelChoice;
import com.provenmap.durableagents.agent.PromptTemplate;
import com.provenmap.durableagents.agent.ToolGrant;
import com.provenmap.durableagents.approval.ApprovalMode;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.hook.AgentHook;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.participant.Capability;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds an agent's effective definition from its profiles, its skills and itself.
 *
 * <p>Order, from general to specific: profiles in the order listed (each profile's own parents first, each profile
 * once), then the skills, then the definition. Rules:
 * <ul>
 *   <li>Instructions: the base prompt first (the definition's, else the most specific profile's), then sections in
 *       order; a later section with the same id replaces the earlier one.</li>
 *   <li>Skills: union by id; a later level can pin a version, change settings, or remove a skill, unless an earlier
 *       level marked it required.</li>
 *   <li>Tools: union. A tool's approval rule is the strictest of all levels that grant it, unless an earlier level
 *       allowed loosening, in which case the most specific level's rule applies.</li>
 *   <li>Budgets: each limit is the lowest set by any level.</li>
 *   <li>Guardrails, hooks, capabilities and agent calls: union, general first.</li>
 *   <li>Model and memory: the most specific level that sets one, unless an earlier level pinned it.</li>
 * </ul>
 * A conflict makes registration fail with every problem listed.
 */
public final class DefinitionResolver {

    private DefinitionResolver() {}

    public static final class ResolutionException extends IllegalStateException {
        public final List<String> problems;

        ResolutionException(String agent, List<String> problems) {
            super("Agent " + agent + " can't be resolved: " + String.join("; ", problems));
            this.problems = List.copyOf(problems);
        }
    }

    private record Grant(ApprovalRule rule, String origin, boolean loosenableBefore) {}

    public static AgentDefinition resolve(AgentDefinition def, SkillRegistry registry) {
        if (!def.needsResolving()) return def;
        List<String> problems = new ArrayList<>();
        Map<String, String> origins = new LinkedHashMap<>();

        // 1. Profiles, general first, each once.
        List<AgentProfile> levels = new ArrayList<>();
        for (String ref : def.profiles()) linearize(ref, registry, levels, new ArrayList<>(), problems);

        PromptTemplate prompt = null;
        String promptOrigin = null;
        Map<String, InstructionSection> sections = new LinkedHashMap<>();
        Map<String, SkillRef> skillRefs = new LinkedHashMap<>();
        Map<String, String> skillOrigin = new LinkedHashMap<>();
        Set<String> requiredSkills = new HashSet<>();
        Map<String, List<Grant>> grants = new LinkedHashMap<>();
        Set<String> loosenable = new HashSet<>();
        List<Guardrail> guardrails = new ArrayList<>();
        List<AgentHook> hooks = new ArrayList<>();
        List<Capability> caps = new ArrayList<>();
        Map<String, AgentCall> calls = new LinkedHashMap<>();
        Budget budget = Budget.UNLIMITED;
        ModelChoice model = null;
        MemoryPolicy memory = null;
        Set<String> pinned = new HashSet<>();

        for (AgentProfile p : levels) {
            String where = "profile " + p.id() + " v" + p.version();
            if (p.prompt() != null) {
                prompt = p.prompt();
                promptOrigin = where;
            }
            for (InstructionSection s : p.instructions()) sections.put(s.id(), s.from(null, where));
            for (SkillRef r : p.skills()) applySkillRef(r, where, skillRefs, skillOrigin, requiredSkills, problems);
            for (ToolGrant g : p.tools()) addGrant(grants, g, where, loosenable);
            loosenable.addAll(p.loosenable());
            guardrails.addAll(p.guardrails());
            hooks.addAll(p.hooks());
            caps.addAll(p.capabilities());
            for (AgentCall c : p.agentCalls()) calls.put(c.name(), c);
            if (p.budget() != null) budget = lower(budget, p.budget());
            if (p.model() != null) {
                if (model != null && pinned.contains("model") && !model.equals(p.model())) {
                    problems.add(where + " changes the model, which an earlier profile pinned");
                } else {
                    model = p.model();
                    origins.put("model", where);
                }
            }
            if (p.memory() != null) {
                if (memory != null && pinned.contains("memory") && !memory.equals(p.memory())) {
                    problems.add(where + " changes memory, which an earlier profile pinned");
                } else {
                    memory = p.memory();
                    origins.put("memory", where);
                }
            }
            pinned.addAll(p.pinned());
        }

        // 2. The definition's own skill references, applied after the profiles'.
        String self = "agent " + def.type() + " v" + def.version();
        for (SkillRef r : def.skills()) applySkillRef(r, self, skillRefs, skillOrigin, requiredSkills, problems);

        // 3. The skills themselves, between the profiles and the definition.
        List<ResolvedSkill> resolved = new ArrayList<>();
        Set<String> present = new HashSet<>(skillRefs.keySet());
        for (SkillRef r : skillRefs.values()) {
            Skill skill = registry.skill(r.id(), r.version()).orElse(null);
            if (skill == null) {
                problems.add("Skill " + r.id() + (r.version() == null ? "" : " v" + r.version()) + " is not registered");
                continue;
            }
            for (String need : skill.requires()) {
                if (!present.contains(need)) problems.add("Skill " + skill.id() + " needs skill " + need);
            }
            String where = "skill " + skill.id() + " v" + skill.version() + " (" + skillOrigin.get(r.id()) + ")";
            ObjectNode settings = skill.defaults();
            if (r.settings() != null && r.settings().isObject()) settings.setAll((ObjectNode) r.settings().deepCopy());
            resolved.add(new ResolvedSkill(skill.id(), skill.version(), skill.description(), settings,
                    requiredSkills.contains(skill.id()), skill.loading(), skillOrigin.get(r.id())));
            origins.put("skill:" + skill.id(), skillOrigin.get(r.id()));
            if (skill.loading() == Skill.Loading.ON_DEMAND) continue; // offered through use_skill
            for (InstructionSection s : skill.instructions()) sections.put(s.id(), s.from(skill.id(), where));
            for (ToolGrant g : skill.tools()) addGrant(grants, g, where, loosenable);
            for (AgentCall c : skill.agentCalls()) calls.put(c.name(), c);
            hooks.addAll(skill.hooks());
        }

        // 4. The definition itself.
        if (def.prompt() != null) {
            prompt = def.prompt();
            promptOrigin = self;
        }
        for (ToolGrant g : def.tools()) addGrant(grants, g, self, loosenable);
        guardrails.addAll(def.guardrails());
        hooks.addAll(def.hooks());
        caps.addAll(def.capabilities());
        for (AgentCall c : def.agentCalls()) calls.put(c.name(), c);
        budget = lower(budget, def.budget());
        if (def.model() != null) {
            if (model != null && pinned.contains("model") && !model.equals(def.model())) {
                problems.add(self + " changes the model, which a profile pinned");
            } else {
                model = def.model();
                origins.put("model", self);
            }
        }
        if (def.memory() != null && !def.memory().equals(MemoryPolicy.KEEP_ALL)) {
            if (memory != null && pinned.contains("memory") && !memory.equals(def.memory())) {
                problems.add(self + " changes memory, which a profile pinned");
            } else {
                memory = def.memory();
                origins.put("memory", self);
            }
        }
        if (prompt == null) problems.add("No prompt: neither the agent nor its profiles have one");
        if (model == null) problems.add("No model: neither the agent nor its profiles name one");
        if (!problems.isEmpty()) throw new ResolutionException(def.type() + " v" + def.version(), problems);
        origins.put("prompt", promptOrigin);

        // Tools: the strictest rule unless loosening was allowed before the most specific grant.
        List<ToolGrant> tools = new ArrayList<>();
        for (Map.Entry<String, List<Grant>> e : grants.entrySet()) {
            List<Grant> gs = e.getValue();
            Grant last = gs.get(gs.size() - 1);
            ApprovalRule rule;
            String origin;
            if (gs.size() > 1 && last.loosenableBefore()) {
                rule = last.rule();
                origin = last.origin();
            } else {
                rule = gs.get(0).rule();
                origin = gs.get(0).origin();
                for (Grant g : gs.subList(1, gs.size())) {
                    if (strictness(g.rule()) > strictness(rule)) {
                        rule = g.rule();
                        origin = g.origin();
                    } else if (strictness(g.rule()) == strictness(rule) && rule.mode() == ApprovalMode.ASK_ABOVE_LIMIT
                            && g.rule().condition() != null && rule.condition() != null
                            && !g.rule().condition().equals(rule.condition())) {
                        rule = new ApprovalRule(rule.mode(), "(" + rule.condition() + ") or (" + g.rule().condition() + ")",
                                rule.role(), rule.timeout(), rule.escalateTo());
                        origin = origin + " and " + g.origin();
                    }
                }
            }
            tools.add(new ToolGrant(e.getKey(), null, rule));
            origins.put("tool:" + e.getKey(), origin + " (" + rule.mode().name().toLowerCase() + ")");
        }
        List<Capability> uniqueCaps = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Capability c : caps) if (seen.add(c.name())) uniqueCaps.add(c);
        for (String call : calls.keySet()) origins.putIfAbsent("agent:" + call, self);

        return def.resolvedAs(prompt, tools, model, budget, memory == null ? MemoryPolicy.KEEP_ALL : memory, guardrails,
                uniqueCaps, new ArrayList<>(calls.values()), hooks, new ArrayList<>(sections.values()), resolved, origins);
    }

    private static void linearize(String ref, SkillRegistry registry, List<AgentProfile> out, List<String> path,
                                  List<String> problems) {
        AgentProfile p = registry.profile(ref).orElse(null);
        if (p == null) {
            problems.add("Profile " + ref + " is not registered");
            return;
        }
        if (path.contains(p.id())) {
            problems.add("Profiles extend each other in a circle: " + String.join(" > ", path) + " > " + p.id());
            return;
        }
        if (out.stream().anyMatch(x -> x.id().equals(p.id()))) return; // a diamond: each profile once
        path.add(p.id());
        for (String parent : p.parents()) linearize(parent, registry, out, path, problems);
        path.remove(path.size() - 1);
        out.add(p);
    }

    private static void applySkillRef(SkillRef r, String where, Map<String, SkillRef> refs, Map<String, String> origin,
                                      Set<String> required, List<String> problems) {
        if (r.removed()) {
            if (required.contains(r.id())) {
                problems.add(where + " removes skill " + r.id() + ", which " + origin.get(r.id()) + " requires");
            } else {
                refs.remove(r.id());
                origin.remove(r.id());
            }
            return;
        }
        SkillRef before = refs.get(r.id());
        if (before == null) {
            refs.put(r.id(), r);
            origin.put(r.id(), where);
        } else {
            JsonNode settings = before.settings();
            if (r.settings() != null) {
                ObjectNode merged = settings == null ? Json.object() : ((ObjectNode) settings).deepCopy();
                merged.setAll((ObjectNode) r.settings().deepCopy());
                settings = merged;
            }
            refs.put(r.id(), new SkillRef(r.id(), r.version() != null ? r.version() : before.version(), settings,
                    before.required() || r.required(), false));
        }
        if (r.required()) required.add(r.id());
    }

    private static void addGrant(Map<String, List<Grant>> grants, ToolGrant g, String where, Set<String> loosenable) {
        ApprovalRule rule = g.approval() == null ? ApprovalRule.never() : g.approval();
        grants.computeIfAbsent(g.tool(), k -> new ArrayList<>()).add(new Grant(rule, where, loosenable.contains(g.tool())));
    }

    static int strictness(ApprovalRule r) {
        return switch (r.mode()) {
            case NEVER_ASK -> 0;
            case ASK_ABOVE_LIMIT -> 1;
            case ALWAYS_ASK -> 2;
            case PROPOSE_ONLY -> 3;
        };
    }

    static Budget lower(Budget a, Budget b) {
        if (b == null) return a;
        return new Budget(minL(a.maxTokensPerCall(), b.maxTokensPerCall()), minD(a.maxSpendPerCall(), b.maxSpendPerCall()),
                minL(a.maxTokensPerSession(), b.maxTokensPerSession()), minD(a.maxSpendPerSession(), b.maxSpendPerSession()),
                minL(a.maxTokensPerDay(), b.maxTokensPerDay()), minD(a.maxSpendPerDay(), b.maxSpendPerDay()));
    }

    private static long minL(long a, long b) {
        if (a <= 0) return b;
        if (b <= 0) return a;
        return Math.min(a, b);
    }

    private static BigDecimal minD(BigDecimal a, BigDecimal b) {
        if (a == null || a.signum() <= 0) return b;
        if (b == null || b.signum() <= 0) return a;
        return a.min(b);
    }
}
