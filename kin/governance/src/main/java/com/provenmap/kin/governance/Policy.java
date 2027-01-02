package com.provenmap.kin.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.internal.JsonSerializable;
import com.provenmap.kin.json.Json;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What people running the application have set while it runs: autonomy, approval rules, limits, budgets, tool and
 * model switches, assignment, skill settings, rollouts, and paused triggers and robots. One version is current for
 * the whole cluster; each change makes a new version. Keys named {@code *} apply to every agent type.
 *
 * @param approver the role asked when autonomy requires approval and the agent declares no role
 * @param hooks    declarative hooks added while running, per agent type or {@code *}; they run before the agent's own
 */
public record Policy(long version, Map<String, Autonomy> autonomy, Map<String, Map<String, ApprovalRule>> rules,
                     Map<String, JsonNode> limits, Map<String, Budget> budgets,
                     Map<String, Map<String, ToolSwitch>> tools, List<String> blockedModels,
                     Map<String, List<String>> assignment, Map<String, Map<String, JsonNode>> skillSettings,
                     Map<String, Rollout> rollouts, List<String> pausedTriggers, List<String> pausedRobots,
                     String approver, Map<String, List<com.provenmap.kin.hook.DeclarativeHook>> hooks)
        implements JsonSerializable {

    public static final String ALL = "*";

    public Policy {
        autonomy = sorted(autonomy);
        rules = sortedNested(rules);
        limits = sorted(limits);
        budgets = sorted(budgets);
        tools = sortedNested(tools);
        blockedModels = blockedModels == null ? List.of() : List.copyOf(new TreeSet<>(blockedModels));
        assignment = sorted(assignment);
        skillSettings = sortedNested(skillSettings);
        rollouts = sorted(rollouts);
        pausedTriggers = pausedTriggers == null ? List.of() : List.copyOf(new TreeSet<>(pausedTriggers));
        pausedRobots = pausedRobots == null ? List.of() : List.copyOf(new TreeSet<>(pausedRobots));
        approver = approver == null || approver.isBlank() ? "operator" : approver;
        TreeMap<String, List<com.provenmap.kin.hook.DeclarativeHook>> h = new TreeMap<>();
        if (hooks != null) hooks.forEach((k, v) -> { if (v != null && !v.isEmpty()) h.put(k, List.copyOf(v)); });
        hooks = java.util.Collections.unmodifiableMap(h);
    }

    public static Policy empty() {
        return new Policy(0, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static <V> Map<String, V> sorted(Map<String, V> m) {
        return m == null ? Map.of() : java.util.Collections.unmodifiableMap(new TreeMap<>(m));
    }

    private static <V> Map<String, Map<String, V>> sortedNested(Map<String, Map<String, V>> m) {
        if (m == null) return Map.of();
        TreeMap<String, Map<String, V>> out = new TreeMap<>();
        m.forEach((k, v) -> { if (v != null && !v.isEmpty()) out.put(k, sorted(v)); });
        return java.util.Collections.unmodifiableMap(out);
    }

    // ---- reading ----

    public Autonomy autonomyOf(String agentType) {
        Autonomy a = autonomy.get(agentType);
        if (a == null) a = autonomy.get(ALL);
        return a == null ? Autonomy.LIMITED : a;
    }

    /** The rule set for this agent's tool, or null when the policy leaves the declared rule. */
    public ApprovalRule ruleOf(String agentType, String tool) {
        Map<String, ApprovalRule> m = rules.get(agentType);
        ApprovalRule r = m == null ? null : m.get(tool);
        if (r == null) {
            Map<String, ApprovalRule> all = rules.get(ALL);
            r = all == null ? null : all.get(tool);
        }
        return r;
    }

    public ToolSwitch switchOf(String agentType, String tool) {
        Map<String, ToolSwitch> m = tools.get(agentType);
        ToolSwitch s = m == null ? null : m.get(tool);
        if (s == null) {
            Map<String, ToolSwitch> all = tools.get(ALL);
            s = all == null ? null : all.get(tool);
        }
        return s == null ? ToolSwitch.ON : s;
    }

    /** The limits for every agent, with this agent's own on top. */
    public ObjectNode limitsOf(String agentType) {
        ObjectNode out = Json.object();
        JsonNode all = limits.get(ALL);
        if (all != null && all.isObject()) out.setAll((ObjectNode) all);
        JsonNode own = limits.get(agentType);
        if (own != null && own.isObject()) out.setAll((ObjectNode) own);
        return out;
    }

    /** The budget set for this agent type, or null to keep the declared one. */
    public Budget budgetOf(String agentType) {
        Budget b = budgets.get(agentType);
        return b != null ? b : budgets.get(ALL);
    }

    public boolean blocks(String model) {
        return model != null && blockedModels.contains(model);
    }

    /** The participant kinds allowed for a workflow's task node, or null to leave it to the application. */
    public List<String> assignmentOf(String workflowId, String nodeId) {
        List<String> k = assignment.get(workflowId + "/" + nodeId);
        if (k == null) k = assignment.get(workflowId);
        if (k == null) k = assignment.get(ALL);
        return k;
    }

    /** Settings for one agent's skill, every agent's first, then this agent's on top; null when none are set. */
    public JsonNode skillSettingsOf(String agentType, String skillId) {
        ObjectNode out = null;
        for (String key : new String[] {ALL, agentType}) {
            Map<String, JsonNode> m = skillSettings.get(key);
            JsonNode v = m == null ? null : m.get(skillId);
            if (v != null && v.isObject()) {
                if (out == null) out = Json.object();
                out.setAll((ObjectNode) v);
            }
        }
        return out;
    }

    /** The hooks added for every agent, then those for this agent type. */
    public List<com.provenmap.kin.hook.DeclarativeHook> hooksOf(String agentType) {
        List<com.provenmap.kin.hook.DeclarativeHook> out = new ArrayList<>(hooks.getOrDefault(ALL, List.of()));
        if (!ALL.equals(agentType)) out.addAll(hooks.getOrDefault(agentType, List.of()));
        return out;
    }

    Policy withHooks(Map<String, List<com.provenmap.kin.hook.DeclarativeHook>> h) {
        return new Policy(version, autonomy, rules, limits, budgets, tools, blockedModels, assignment, skillSettings,
                rollouts, pausedTriggers, pausedRobots, approver, h);
    }

    public Rollout rolloutOf(String agentType) {
        return rollouts.get(agentType);
    }

    public boolean triggerPaused(String name) {
        return pausedTriggers.contains(name);
    }

    public boolean robotPaused(String robotId) {
        return pausedRobots.contains(robotId);
    }

    // ---- changing ----

    Policy next(Map<String, Autonomy> autonomy, Map<String, Map<String, ApprovalRule>> rules, Map<String, JsonNode> limits,
                Map<String, Budget> budgets, Map<String, Map<String, ToolSwitch>> tools, List<String> blockedModels,
                Map<String, List<String>> assignment, Map<String, Map<String, JsonNode>> skillSettings,
                Map<String, Rollout> rollouts, List<String> pausedTriggers, List<String> pausedRobots, String approver) {
        return new Policy(version, autonomy, rules, limits, budgets, tools, blockedModels, assignment, skillSettings,
                rollouts, pausedTriggers, pausedRobots, approver, this.hooks);
    }

    public Policy withVersion(long v) {
        return new Policy(v, autonomy, rules, limits, budgets, tools, blockedModels, assignment, skillSettings, rollouts,
                pausedTriggers, pausedRobots, approver, hooks);
    }

    /** One line per value that differs, such as {@code autonomy.returns-assistant: LIMITED → FULL}. */
    public static List<String> diff(Policy before, Policy after) {
        List<String> out = new ArrayList<>();
        ObjectNode a = (ObjectNode) Json.toJson(before.withVersion(0));
        ObjectNode b = (ObjectNode) Json.toJson(after.withVersion(0));
        diff("", a, b, out);
        return out;
    }

    /** The changes that turn {@code before} into {@code after}, apart from the version. */
    static List<PolicyChange> changes(Policy before, Policy after) {
        List<PolicyChange> out = new ArrayList<>();
        each(before.autonomy, after.autonomy, (k, v) -> out.add(new PolicyChange.SetAutonomy(k, v)));
        eachNested(before.rules, after.rules, (k, n, v) -> out.add(new PolicyChange.SetRule(k, n, v)));
        each(before.limits, after.limits, (k, v) -> out.add(new PolicyChange.SetLimits(k, v)));
        each(before.budgets, after.budgets, (k, v) -> out.add(new PolicyChange.SetBudget(k, v)));
        eachNested(before.tools, after.tools, (k, n, v) -> out.add(new PolicyChange.SetToolSwitch(k, n, v)));
        eachListed(before.blockedModels, after.blockedModels, (m, on) -> out.add(new PolicyChange.BlockModel(m, on)));
        each(before.assignment, after.assignment, (k, v) -> out.add(new PolicyChange.SetAssignment(k, v)));
        eachNested(before.skillSettings, after.skillSettings,
                (k, n, v) -> out.add(new PolicyChange.SetSkillSettings(k, n, v)));
        each(before.rollouts, after.rollouts, (k, v) -> out.add(new PolicyChange.SetRollout(k, v)));
        eachListed(before.pausedTriggers, after.pausedTriggers, (t, on) -> out.add(new PolicyChange.PauseTrigger(t, on)));
        eachListed(before.pausedRobots, after.pausedRobots, (r, on) -> out.add(new PolicyChange.PauseRobot(r, on)));
        if (!before.approver.equals(after.approver)) out.add(new PolicyChange.SetApprover(after.approver));
        // Hooks run in order, and setting one puts it last: take the agent type's hooks out and add them again.
        each(before.hooks, after.hooks, (k, v) -> {
            for (var h : before.hooks.getOrDefault(k, List.of())) out.add(new PolicyChange.RemoveHook(k, h.id()));
            if (v != null) for (var h : v) out.add(new PolicyChange.SetHook(k, h));
        });
        return out;
    }

    private interface Nested<V> {
        void accept(String outer, String inner, V value);
    }

    /** Calls {@code changed} for each key whose value differs, with the new value or null. */
    private static <V> void each(Map<String, V> a, Map<String, V> b, java.util.function.BiConsumer<String, V> changed) {
        TreeSet<String> keys = new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (String k : keys) if (!java.util.Objects.equals(a.get(k), b.get(k))) changed.accept(k, b.get(k));
    }

    private static <V> void eachNested(Map<String, Map<String, V>> a, Map<String, Map<String, V>> b, Nested<V> changed) {
        TreeSet<String> keys = new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (String k : keys) {
            each(a.getOrDefault(k, Map.of()), b.getOrDefault(k, Map.of()), (n, v) -> changed.accept(k, n, v));
        }
    }

    private static void eachListed(List<String> a, List<String> b, java.util.function.BiConsumer<String, Boolean> changed) {
        for (String x : a) if (!b.contains(x)) changed.accept(x, false);
        for (String x : b) if (!a.contains(x)) changed.accept(x, true);
    }

    private static void diff(String path, JsonNode a, JsonNode b, List<String> out) {
        // A side that is missing next to an object counts as an empty object, so each value gets its own line.
        boolean aNone = a == null || a.isNull(), bNone = b == null || b.isNull();
        if ((a != null && a.isObject() || aNone) && (b != null && b.isObject() || bNone) && !(aNone && bNone)) {
            if (aNone) a = Json.object();
            if (bNone) b = Json.object();
            TreeSet<String> names = new TreeSet<>();
            for (Iterator<String> it = a.fieldNames(); it.hasNext(); ) names.add(it.next());
            for (Iterator<String> it = b.fieldNames(); it.hasNext(); ) names.add(it.next());
            for (String n : names) diff(path.isEmpty() ? n : path + "." + n, a.get(n), b.get(n), out);
            return;
        }
        boolean aEmpty = a == null || a.isNull() || (a.isContainerNode() && a.isEmpty());
        boolean bEmpty = b == null || b.isNull() || (b.isContainerNode() && b.isEmpty());
        if (aEmpty && bEmpty) return;
        if (a != null && a.equals(b)) return;
        out.add(path + ": " + (aEmpty ? "(none)" : text(a)) + " → " + (bEmpty ? "(none)" : text(b)));
    }

    private static String text(JsonNode n) {
        return n.isTextual() ? n.asText() : Json.write(n);
    }
}
