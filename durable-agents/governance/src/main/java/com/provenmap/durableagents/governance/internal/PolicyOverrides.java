package com.provenmap.durableagents.governance.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.approval.ApprovalPolicy;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.extension.RuntimeOverrides;
import com.provenmap.durableagents.governance.Policy;
import com.provenmap.durableagents.governance.Rollout;
import com.provenmap.durableagents.governance.ToolSwitch;
import com.provenmap.durableagents.hook.AgentHook;
import com.provenmap.durableagents.participant.AssignmentPolicy;

import java.util.List;
import java.util.function.Supplier;

/** What the runtime reads from the live policy: autonomy and rules, switches, budgets, rollouts, hooks and pauses. */
public final class PolicyOverrides implements RuntimeOverrides {

    private final Supplier<Policy> policy;
    private volatile PolicyApprovals approvals;

    public PolicyOverrides(Supplier<Policy> policy) {
        this.policy = policy;
    }

    /** These overrides as policy {@code p} would set them; for previews. */
    public static PolicyOverrides view(Policy p) {
        return new PolicyOverrides(() -> p);
    }

    /** The approval policy the runtime uses: the application's, under the policy's autonomy and rules. */
    public PolicyApprovals approvals() {
        PolicyApprovals a = approvals;
        return a != null ? a : new PolicyApprovals(null, policy);
    }

    @Override
    public ApprovalPolicy approvals(ApprovalPolicy application) {
        approvals = new PolicyApprovals(application, policy);
        return approvals;
    }

    @Override
    public ApprovalRule agentCallRule(String agentType, String tool, ApprovalRule declared) {
        return approvals().ruleForAgentCall(agentType, tool, declared);
    }

    @Override
    public AssignmentPolicy assignment(AssignmentPolicy application) {
        return new PolicyAssignment(application, policy);
    }

    @Override
    public boolean robotPaused(String robotId) {
        return policy.get().robotPaused(robotId);
    }

    @Override
    public boolean triggerPaused(String trigger) {
        return policy.get().triggerPaused(trigger);
    }

    @Override
    public JsonNode skillSettings(String agentType, String skillId) {
        return policy.get().skillSettingsOf(agentType, skillId);
    }

    @Override
    public Budget budget(String agentType) {
        return policy.get().budgetOf(agentType);
    }

    @Override
    public boolean toolOff(String agentType, String tool) {
        return policy.get().switchOf(agentType, tool) == ToolSwitch.OFF;
    }

    @Override
    public boolean modelBlocked(String model) {
        return policy.get().blocks(model);
    }

    @Override
    public String versionFor(String agentType, String sessionId) {
        Rollout r = policy.get().rolloutOf(agentType);
        return r != null && r.covers(sessionId) ? r.version() : null;
    }

    @Override
    public List<AgentHook> hooks(String agentType) {
        return List.copyOf(policy.get().hooksOf(agentType));
    }
}
