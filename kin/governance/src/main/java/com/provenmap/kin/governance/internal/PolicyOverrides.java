package com.provenmap.kin.governance.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.approval.ApprovalPolicy;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.extension.RuntimeOverrides;
import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.governance.Rollout;
import com.provenmap.kin.governance.ToolSwitch;
import com.provenmap.kin.hook.AgentHook;
import com.provenmap.kin.participant.AssignmentPolicy;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/** What the runtime reads from the live policy: autonomy and rules, switches, budgets, rollouts, hooks and pauses. */
public final class PolicyOverrides implements RuntimeOverrides {

    private final Supplier<Policy> policy;
    private volatile PolicyApprovals approvals;

    private final CompletionStage<Void> ready;

    /** @param ready completes when {@code policy} gives the policy in force and not the empty one */
    public PolicyOverrides(Supplier<Policy> policy, CompletionStage<Void> ready) {
        this.policy = policy;
        this.ready = ready;
    }

    /** These overrides as policy {@code p} would set them; for previews. */
    public static PolicyOverrides view(Policy p) {
        return new PolicyOverrides(() -> p, CompletableFuture.completedFuture(null));
    }

    /** The approval policy the runtime uses: the application's, under the policy's autonomy and rules. */
    public PolicyApprovals approvals() {
        PolicyApprovals a = approvals;
        return a != null ? a : new PolicyApprovals(null, policy);
    }

    @Override
    public CompletionStage<Void> ready() {
        return ready;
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
