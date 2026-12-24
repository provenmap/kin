package com.provenmap.durableagents.governance;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One change to the {@link Policy}. A null value clears the setting. {@code agentType} may be {@code *} for every
 * agent type.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "change")
@JsonSubTypes({
        @JsonSubTypes.Type(value = PolicyChange.SetAutonomy.class, name = "autonomy"),
        @JsonSubTypes.Type(value = PolicyChange.SetRule.class, name = "rule"),
        @JsonSubTypes.Type(value = PolicyChange.SetLimits.class, name = "limits"),
        @JsonSubTypes.Type(value = PolicyChange.SetBudget.class, name = "budget"),
        @JsonSubTypes.Type(value = PolicyChange.SetToolSwitch.class, name = "tool"),
        @JsonSubTypes.Type(value = PolicyChange.BlockModel.class, name = "model"),
        @JsonSubTypes.Type(value = PolicyChange.SetAssignment.class, name = "assignment"),
        @JsonSubTypes.Type(value = PolicyChange.SetSkillSettings.class, name = "skillSettings"),
        @JsonSubTypes.Type(value = PolicyChange.SetRollout.class, name = "rollout"),
        @JsonSubTypes.Type(value = PolicyChange.PauseTrigger.class, name = "trigger"),
        @JsonSubTypes.Type(value = PolicyChange.PauseRobot.class, name = "robot"),
        @JsonSubTypes.Type(value = PolicyChange.SetApprover.class, name = "approver"),
        @JsonSubTypes.Type(value = PolicyChange.SetHook.class, name = "hook"),
        @JsonSubTypes.Type(value = PolicyChange.RemoveHook.class, name = "removeHook")})
public sealed interface PolicyChange extends JsonSerializable {

    Policy apply(Policy p);

    /** True for changes that give agents more room, which a second person may have to review. */
    default boolean loosens(Policy before) {
        return false;
    }

    record SetAutonomy(String agentType, Autonomy level) implements PolicyChange {
        public Policy apply(Policy p) {
            Map<String, Autonomy> m = new HashMap<>(p.autonomy());
            put(m, agentType, level);
            return p.next(m, p.rules(), p.limits(), p.budgets(), p.tools(), p.blockedModels(), p.assignment(),
                    p.skillSettings(), p.rollouts(), p.pausedTriggers(), p.pausedRobots(), p.approver());
        }

        public boolean loosens(Policy before) {
            Autonomy now = level == null ? Autonomy.LIMITED : level;
            return now.ordinal() > before.autonomyOf(agentType).ordinal();
        }
    }

    record SetRule(String agentType, String tool, ApprovalRule rule) implements PolicyChange {
        public Policy apply(Policy p) {
            return p.next(p.autonomy(), putNested(p.rules(), agentType, tool, rule), p.limits(), p.budgets(), p.tools(),
                    p.blockedModels(), p.assignment(), p.skillSettings(), p.rollouts(), p.pausedTriggers(),
                    p.pausedRobots(), p.approver());
        }

        public boolean loosens(Policy before) {
            return rule == null || rule.mode() == com.provenmap.durableagents.approval.ApprovalMode.NEVER_ASK;
        }
    }

    record SetLimits(String agentType, JsonNode limits) implements PolicyChange {
        public Policy apply(Policy p) {
            Map<String, JsonNode> m = new HashMap<>(p.limits());
            put(m, agentType, limits);
            return p.next(p.autonomy(), p.rules(), m, p.budgets(), p.tools(), p.blockedModels(), p.assignment(),
                    p.skillSettings(), p.rollouts(), p.pausedTriggers(), p.pausedRobots(), p.approver());
        }

        public boolean loosens(Policy before) {
            return raisesANumber(before.limits().get(agentType), limits);
        }
    }

    record SetBudget(String agentType, Budget budget) implements PolicyChange {
        public Policy apply(Policy p) {
            Map<String, Budget> m = new HashMap<>(p.budgets());
            put(m, agentType, budget);
            return p.next(p.autonomy(), p.rules(), p.limits(), m, p.tools(), p.blockedModels(), p.assignment(),
                    p.skillSettings(), p.rollouts(), p.pausedTriggers(), p.pausedRobots(), p.approver());
        }

        public boolean loosens(Policy before) {
            Budget old = before.budgets().get(agentType);
            return old != null && (budget == null || raisesANumber(com.provenmap.durableagents.json.Json.toJson(old),
                    com.provenmap.durableagents.json.Json.toJson(budget)));
        }
    }

    record SetToolSwitch(String agentType, String tool, ToolSwitch setting) implements PolicyChange {
        public Policy apply(Policy p) {
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(),
                    putNested(p.tools(), agentType, tool, setting == ToolSwitch.ON ? null : setting), p.blockedModels(),
                    p.assignment(), p.skillSettings(), p.rollouts(), p.pausedTriggers(), p.pausedRobots(), p.approver());
        }

        public boolean loosens(Policy before) {
            ToolSwitch now = setting == null ? ToolSwitch.ON : setting;
            return before.switchOf(agentType, tool) != ToolSwitch.ON && now == ToolSwitch.ON;
        }
    }

    record BlockModel(String model, boolean blocked) implements PolicyChange {
        public Policy apply(Policy p) {
            List<String> m = new ArrayList<>(p.blockedModels());
            m.remove(model);
            if (blocked) m.add(model);
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(), p.tools(), m, p.assignment(),
                    p.skillSettings(), p.rollouts(), p.pausedTriggers(), p.pausedRobots(), p.approver());
        }
    }

    /** @param target a workflow id, {@code workflowId/nodeId}, or {@code *}; kinds are person, agent and robot */
    record SetAssignment(String target, List<String> kinds) implements PolicyChange {
        public Policy apply(Policy p) {
            Map<String, List<String>> m = new HashMap<>(p.assignment());
            put(m, target, kinds == null ? null : List.copyOf(kinds));
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(), p.tools(), p.blockedModels(), m,
                    p.skillSettings(), p.rollouts(), p.pausedTriggers(), p.pausedRobots(), p.approver());
        }

        public boolean loosens(Policy before) {
            return kinds == null || kinds.contains("agent");
        }
    }

    record SetSkillSettings(String agentType, String skillId, JsonNode settings) implements PolicyChange {
        public Policy apply(Policy p) {
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(), p.tools(), p.blockedModels(), p.assignment(),
                    putNested(p.skillSettings(), agentType, skillId, settings), p.rollouts(), p.pausedTriggers(),
                    p.pausedRobots(), p.approver());
        }

        public boolean loosens(Policy before) {
            Map<String, JsonNode> m = before.skillSettings().get(agentType);
            return raisesANumber(m == null ? null : m.get(skillId), settings);
        }
    }

    record SetRollout(String agentType, Rollout rollout) implements PolicyChange {
        public Policy apply(Policy p) {
            Map<String, Rollout> m = new HashMap<>(p.rollouts());
            put(m, agentType, rollout);
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(), p.tools(), p.blockedModels(), p.assignment(),
                    p.skillSettings(), m, p.pausedTriggers(), p.pausedRobots(), p.approver());
        }
    }

    record PauseTrigger(String trigger, boolean paused) implements PolicyChange {
        public Policy apply(Policy p) {
            List<String> m = new ArrayList<>(p.pausedTriggers());
            m.remove(trigger);
            if (paused) m.add(trigger);
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(), p.tools(), p.blockedModels(), p.assignment(),
                    p.skillSettings(), p.rollouts(), m, p.pausedRobots(), p.approver());
        }
    }

    record PauseRobot(String robotId, boolean paused) implements PolicyChange {
        public Policy apply(Policy p) {
            List<String> m = new ArrayList<>(p.pausedRobots());
            m.remove(robotId);
            if (paused) m.add(robotId);
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(), p.tools(), p.blockedModels(), p.assignment(),
                    p.skillSettings(), p.rollouts(), p.pausedTriggers(), m, p.approver());
        }
    }

    record SetApprover(String role) implements PolicyChange {
        public Policy apply(Policy p) {
            return p.next(p.autonomy(), p.rules(), p.limits(), p.budgets(), p.tools(), p.blockedModels(), p.assignment(),
                    p.skillSettings(), p.rollouts(), p.pausedTriggers(), p.pausedRobots(), role);
        }
    }

    /** Adds a declarative hook for an agent type (or {@code *}), or replaces the one with the same id. */
    record SetHook(String agentType, com.provenmap.durableagents.hook.DeclarativeHook hook) implements PolicyChange {
        public Policy apply(Policy p) {
            if (hook == null) throw new IllegalArgumentException("SetHook needs a hook");
            Map<String, List<com.provenmap.durableagents.hook.DeclarativeHook>> m = new HashMap<>(p.hooks());
            List<com.provenmap.durableagents.hook.DeclarativeHook> l = new ArrayList<>(m.getOrDefault(agentType, List.of()));
            l.removeIf(h -> h.id().equals(hook.id()));
            l.add(hook);
            put(m, agentType, l);
            return p.withHooks(m);
        }
    }

    record RemoveHook(String agentType, String hookId) implements PolicyChange {
        public Policy apply(Policy p) {
            Map<String, List<com.provenmap.durableagents.hook.DeclarativeHook>> m = new HashMap<>(p.hooks());
            List<com.provenmap.durableagents.hook.DeclarativeHook> l = new ArrayList<>(m.getOrDefault(agentType, List.of()));
            l.removeIf(h -> h.id().equals(hookId));
            put(m, agentType, l.isEmpty() ? null : l);
            return p.withHooks(m);
        }

        public boolean loosens(Policy before) {
            return true;
        }
    }

    private static <V> void put(Map<String, V> m, String key, V value) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("A policy change needs a target");
        if (value == null) m.remove(key);
        else m.put(key, value);
    }

    private static <V> Map<String, Map<String, V>> putNested(Map<String, Map<String, V>> m, String outer, String inner,
                                                              V value) {
        Map<String, Map<String, V>> out = new HashMap<>(m);
        Map<String, V> in = new HashMap<>(out.getOrDefault(outer, Map.of()));
        put(in, inner, value);
        if (in.isEmpty()) out.remove(outer);
        else out.put(outer, in);
        return out;
    }

    /** True when any number in {@code after} is higher than the same field in {@code before}, or a field was removed. */
    static boolean raisesANumber(JsonNode before, JsonNode after) {
        if (before == null || before.isNull()) return false;
        if (after == null || after.isNull()) return true;
        if (before.isNumber() && after.isNumber()) return after.decimalValue().compareTo(before.decimalValue()) > 0
                || (before.decimalValue().signum() > 0 && after.decimalValue().signum() == 0);
        if (before.isObject()) {
            for (var it = before.fields(); it.hasNext(); ) {
                var e = it.next();
                if (raisesANumber(e.getValue(), after.get(e.getKey()))) return true;
            }
        }
        return false;
    }
}
