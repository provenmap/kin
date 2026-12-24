package com.provenmap.durableagents.governance;

import java.math.BigDecimal;

/**
 * What a control action acts on, with the facts scopes are checked against.
 *
 * @param kind agent, session, turn, task, instance, step, trigger, robot, policy, subject or audit
 */
public record Target(String kind, String id, String agentType, String workflowId, String role, BigDecimal amount) {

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
