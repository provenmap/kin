package com.provenmap.kin.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.inbox.HumanTask;

import java.math.BigDecimal;

/**
 * What a control action acts on, with the facts scopes are checked against.
 *
 * @param kind          agent, session, turn, task, instance, step, trigger, robot, policy, subject or audit
 * @param amount        for a task: the amount it is about, or null when it has none
 * @param amountUnknown true when the task has an amount that cannot be read, or its details are gone; no role limited
 *                      to an amount covers it
 */
public record Target(String kind, String id, String agentType, String workflowId, String role, BigDecimal amount,
                     boolean amountUnknown) {

    public Target(String kind, String id, String agentType, String workflowId, String role, BigDecimal amount) {
        this(kind, id, agentType, workflowId, role, amount, false);
    }

    public static Target agent(String agentType) {
        return new Target("agent", agentType, agentType, null, null, null);
    }

    public static Target session(String agentType, String sessionId) {
        return new Target("session", agentType + "/" + sessionId, agentType, null, null, null);
    }

    public static Target turn(String agentType, String sessionId, String turnId) {
        return new Target("turn", agentType + "/" + sessionId + "/" + turnId, agentType, null, null, null);
    }

    public static Target task(String taskId, String role, BigDecimal amount) {
        return new Target("task", taskId, null, null, role, amount);
    }

    /**
     * A task with the amount in its details, which is how {@link Governance} and the console both read it.
     *
     * @param details the task's details from the payload store, or null when they are gone
     */
    public static Target task(HumanTask task, JsonNode details) {
        if (details == null) {
            return new Target("task", task.taskId(), null, null, task.role(), null, task.detailsRef() != null);
        }
        for (JsonNode n : new JsonNode[] {details.path("args").path("amount"), details.path("amount"),
                details.path("input").path("amount")}) {
            if (n.isMissingNode() || n.isNull()) continue;
            BigDecimal amount = readAmount(n);
            return new Target("task", task.taskId(), null, null, task.role(), amount, amount == null);
        }
        return task(task.taskId(), task.role(), null);
    }

    /**
     * This task as a decision would leave it: with the larger of its own amount and the one in {@code data}, what the
     * person sends with the decision. {@code replaces} is true when that takes the place of the call's arguments, so
     * leaving the amount out does not pass for having none.
     */
    Target withDecision(JsonNode data, boolean replaces) {
        if (data == null || data.isNull()) return this;
        JsonNode n = data.path("amount");
        if (n.isMissingNode() || n.isNull()) {
            return replaces && amount != null ? new Target(kind, id, agentType, workflowId, role, amount, true) : this;
        }
        BigDecimal sent = readAmount(n);
        BigDecimal larger = sent == null ? amount : amount == null ? sent : amount.max(sent);
        return new Target(kind, id, agentType, workflowId, role, larger, amountUnknown || sent == null);
    }

    /** A number, or text that is one; null for anything else, and for numbers too large to be an amount. */
    private static BigDecimal readAmount(JsonNode n) {
        try {
            BigDecimal d = n.isNumber() ? n.decimalValue() : n.isTextual() ? new BigDecimal(n.asText().trim()) : null;
            // "1e999999999" is a valid number that would take gigabytes to write out.
            return d == null || Math.abs((long) d.scale()) > 100 || d.precision() > 100 ? null : d.stripTrailingZeros();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static Target instance(String instanceId, String workflowId) {
        return new Target("instance", instanceId, null, workflowId, null, null);
    }

    public static Target step(String instanceId, String workflowId, String stepKey) {
        return new Target("step", instanceId + "/" + stepKey, null, workflowId, null, null);
    }

    public static Target trigger(String name) {
        return new Target("trigger", name, null, null, null, null);
    }

    public static Target robot(String robotId) {
        return new Target("robot", robotId, null, null, null, null);
    }

    public static Target policy() {
        return new Target("policy", "policy", null, null, null, null);
    }

    public static Target subject(String subjectId) {
        return new Target("subject", subjectId, null, null, null, null);
    }

    public static Target workflow(String workflowId) {
        return new Target("workflow", workflowId, null, workflowId, null, null);
    }
}
