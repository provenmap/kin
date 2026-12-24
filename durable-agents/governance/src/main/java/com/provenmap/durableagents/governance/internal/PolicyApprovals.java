package com.provenmap.durableagents.governance.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.approval.ApprovalMode;
import com.provenmap.durableagents.approval.ApprovalPolicy;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.governance.Policy;
import com.provenmap.durableagents.governance.ToolSwitch;
import com.provenmap.durableagents.json.Json;

/**
 * The approval policy the runtime uses: the live {@link Policy} decides first, then the application's own
 * {@link ApprovalPolicy} sees the result and may make it stricter, never looser.
 *
 * <p>For a tool call: a rule the policy sets for the tool wins; otherwise the agent's autonomy level turns the
 * declared rule into SUGGEST (propose only), APPROVE (always ask), LIMITED (as declared) or FULL (never ask). A tool
 * switched to ASK always asks. Calls to other agents get the policy's rules and switches, but not autonomy.
 */
public final class PolicyApprovals implements ApprovalPolicy {

    private final ApprovalPolicy app;
    private final java.util.function.Supplier<Policy> cache;

    public PolicyApprovals(ApprovalPolicy app, java.util.function.Supplier<Policy> cache) {
        this.app = app == null ? ApprovalPolicy.DECLARED : app;
        this.cache = cache;
    }

    @Override
    public ApprovalRule ruleFor(String agentType, String toolName, ApprovalRule declared) {
        return decide(agentType, toolName, declared, true);
    }

    /** The rule for a call to another agent: the policy's rules and switches apply, autonomy does not. */
    public ApprovalRule ruleForAgentCall(String agentType, String toolName, ApprovalRule declared) {
        return decide(agentType, toolName, declared, false);
    }

    /** The rule this call would get under policy {@code p}, which need not be the one in force; for previews. */
    public ApprovalRule ruleFor(Policy p, String agentType, String toolName, ApprovalRule declared) {
        return decide(p, agentType, toolName, declared, true);
    }

    private ApprovalRule decide(String agentType, String toolName, ApprovalRule declared, boolean autonomy) {
        return decide(cache.get(), agentType, toolName, declared, autonomy);
    }

    private ApprovalRule decide(Policy p, String agentType, String toolName, ApprovalRule declared, boolean autonomy) {
        ApprovalRule base = declared == null ? ApprovalRule.never() : declared;
        String role = base.role() != null ? base.role() : p.approver();
        ApprovalRule rule = p.ruleOf(agentType, toolName);
        if (rule == null) {
            rule = !autonomy ? base : switch (p.autonomyOf(agentType)) {
                case SUGGEST -> keepTimeout(ApprovalRule.proposeOnly(role), base);
                case APPROVE -> base.mode() == ApprovalMode.PROPOSE_ONLY ? base : keepTimeout(ApprovalRule.always(role), base);
                case LIMITED -> base;
                case FULL -> ApprovalRule.never();
            };
        }
        if (p.switchOf(agentType, toolName) == ToolSwitch.ASK && rank(rule) < rank(ApprovalRule.always(role))) {
            rule = keepTimeout(ApprovalRule.always(rule.role() != null ? rule.role() : role), base);
        }
        ApprovalRule appRule = app.ruleFor(agentType, toolName, rule);
        return appRule != null && rank(appRule) >= rank(rule) ? appRule : rule;
    }

    private static ApprovalRule keepTimeout(ApprovalRule r, ApprovalRule base) {
        return base.timeout() == null ? r : r.withTimeout(base.timeout(), base.escalateTo());
    }

    static int rank(ApprovalRule r) {
        return switch (r.mode()) {
            case NEVER_ASK -> 0;
            case ASK_ABOVE_LIMIT -> 1;
            case ALWAYS_ASK -> 2;
            case PROPOSE_ONLY -> 3;
        };
    }

    @Override
    public JsonNode limits(String agentType) {
        return limits(cache.get(), agentType);
    }

    /** The limits under policy {@code p}; for previews. */
    public ObjectNode limits(Policy p, String agentType) {
        ObjectNode out = Json.object();
        JsonNode own = app.limits(agentType);
        if (own != null && own.isObject()) out.setAll((ObjectNode) own);
        out.setAll(p.limitsOf(agentType));
        return out;
    }
}
