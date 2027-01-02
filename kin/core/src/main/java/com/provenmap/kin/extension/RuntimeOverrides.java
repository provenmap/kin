package com.provenmap.kin.extension;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.approval.ApprovalPolicy;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.hook.AgentHook;
import com.provenmap.kin.participant.AssignmentPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Settings that change while the application runs, read by the runtime at each turn, tool call, assignment and
 * trigger. Every method has a default that leaves the application's own definitions alone, so without an extension
 * that overrides them, agents and workflows run exactly as declared. The governance module implements this from its
 * live policy.
 *
 * <p>Methods are called often and on the runtime's own threads: answer from memory, never block.
 */
public interface RuntimeOverrides {

    RuntimeOverrides NONE = new RuntimeOverrides() {};

    /**
     * Completes once the settings are loaded. Until then this node starts no session, workflow or trigger: what
     * arrives for them waits. Complete by default.
     */
    default CompletionStage<Void> ready() {
        return CompletableFuture.completedFuture(null);
    }

    /** Wraps the application's approval policy. The result should only make calls stricter. */
    default ApprovalPolicy approvals(ApprovalPolicy application) {
        return application;
    }

    /** The rule for one agent calling another as a tool. */
    default ApprovalRule agentCallRule(String agentType, String tool, ApprovalRule declared) {
        return declared;
    }

    /** Wraps the application's assignment policy for workflow tasks. */
    default AssignmentPolicy assignment(AssignmentPolicy application) {
        return application;
    }

    /** A paused robot gets no new tasks. */
    default boolean robotPaused(String robotId) {
        return false;
    }

    /** A paused trigger starts nothing; running it by hand still works. */
    default boolean triggerPaused(String trigger) {
        return false;
    }

    /** Values for one skill's settings on one agent type, applied over the skill's resolved values; null for none. */
    default JsonNode skillSettings(String agentType, String skillId) {
        return null;
    }

    /** A budget that replaces the declared one; null keeps the declared budget. */
    default Budget budget(String agentType) {
        return null;
    }

    /** A tool switched off is not offered to the model and is refused if called. */
    default boolean toolOff(String agentType, String tool) {
        return false;
    }

    /** A blocked model is replaced by its fallback; a turn with no usable model fails. */
    default boolean modelBlocked(String model) {
        return false;
    }

    /** The agent version a new turn of this session runs, such as for a gradual rollout; null for the active one. */
    default String versionFor(String agentType, String sessionId) {
        return null;
    }

    /** Hooks added while running; they run before the agent's own hooks. */
    default List<AgentHook> hooks(String agentType) {
        return List.of();
    }

    /** Several overrides as one: wrappers nest in order, switches add up, and the first value given wins. */
    static RuntimeOverrides all(List<RuntimeOverrides> list) {
        List<RuntimeOverrides> all = List.copyOf(list);
        if (all.isEmpty()) return NONE;
        if (all.size() == 1) return all.get(0);
        return new RuntimeOverrides() {
            private final CompletionStage<Void> ready = CompletableFuture.allOf(all.stream()
                    .map(o -> o.ready().toCompletableFuture()).toArray(CompletableFuture[]::new));

            public CompletionStage<Void> ready() {
                return ready;
            }

            public ApprovalPolicy approvals(ApprovalPolicy a) {
                for (RuntimeOverrides o : all) a = o.approvals(a);
                return a;
            }

            public ApprovalRule agentCallRule(String t, String tool, ApprovalRule d) {
                for (RuntimeOverrides o : all) d = o.agentCallRule(t, tool, d);
                return d;
            }

            public AssignmentPolicy assignment(AssignmentPolicy a) {
                for (RuntimeOverrides o : all) a = o.assignment(a);
                return a;
            }

            public boolean robotPaused(String id) {
                return all.stream().anyMatch(o -> o.robotPaused(id));
            }

            public boolean triggerPaused(String t) {
                return all.stream().anyMatch(o -> o.triggerPaused(t));
            }

            public JsonNode skillSettings(String t, String s) {
                ObjectNode merged = null;
                for (RuntimeOverrides o : all) {
                    JsonNode v = o.skillSettings(t, s);
                    if (v == null || !v.isObject()) continue;
                    if (merged == null) merged = ((ObjectNode) v).deepCopy();
                    else merged.setAll((ObjectNode) v);
                }
                return merged;
            }

            public Budget budget(String t) {
                return all.stream().map(o -> o.budget(t)).filter(b -> b != null).findFirst().orElse(null);
            }

            public boolean toolOff(String t, String tool) {
                return all.stream().anyMatch(o -> o.toolOff(t, tool));
            }

            public boolean modelBlocked(String m) {
                return all.stream().anyMatch(o -> o.modelBlocked(m));
            }

            public String versionFor(String t, String s) {
                return all.stream().map(o -> o.versionFor(t, s)).filter(v -> v != null).findFirst().orElse(null);
            }

            public List<AgentHook> hooks(String t) {
                List<AgentHook> out = new ArrayList<>();
                for (RuntimeOverrides o : all) out.addAll(o.hooks(t));
                return out;
            }
        };
    }
}
