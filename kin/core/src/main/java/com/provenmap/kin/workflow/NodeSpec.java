package com.provenmap.kin.workflow;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.internal.JsonSerializable;

import java.util.List;

/**
 * One node of a graph spec. Which fields apply depends on {@code type}; the validator checks them.
 *
 * <table>
 *   <tr><th>type</th><th>fields</th></tr>
 *   <tr><td>agent</td><td>agent, session ("instance" or "step"), input, output</td></tr>
 *   <tr><td>tool</td><td>tool, input, output</td></tr>
 *   <tr><td>decision</td><td>branches [{when, next}], otherwise</td></tr>
 *   <tr><td>human</td><td>role, title, escalateTo, input (details shown), output</td></tr>
 *   <tr><td>task</td><td>assignTo {capability, kinds, when}, role (inbox used when no one can take it), title,
 *       escalateTo (a capability), input, output</td></tr>
 *   <tr><td>external</td><td>system, input, output</td></tr>
 *   <tr><td>timer</td><td>duration (ISO-8601) or until (expression giving a timestamp)</td></tr>
 *   <tr><td>event</td><td>event (type), correlation (expression giving the key), output</td></tr>
 *   <tr><td>subflow</td><td>workflow (spec id), input, output</td></tr>
 *   <tr><td>parallel</td><td>paths (node ids that start each branch), join (the join node)</td></tr>
 *   <tr><td>join</td><td>next</td></tr>
 *   <tr><td>end</td><td>result (expression giving the workflow's result)</td></tr>
 *   <tr><td>fail</td><td>reason</td></tr>
 *   <tr><td>plan</td><td>agent (the planner), goal, allow, limits, approvePlan, replan, input, output</td></tr>
 * </table>
 *
 * Every node except end and fail has {@code next}. Steps that call out may have {@code retry}, {@code timeout},
 * {@code onError} (the node to go to when retries run out) and {@code compensate} (the node that undoes the step
 * if the workflow later fails). {@code input} is an expression over {@code {state, input, instance}};
 * {@code output} is the state path the step's result is written to (default: the node id).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record NodeSpec(String id, String type, String name, String next, String onError, RetrySpec retry,
                       String timeout, String input, String output, String compensate,
                       String agent, String session, String tool, List<Branch> branches, String otherwise,
                       String role, String title, String escalateTo, String system, String duration, String until,
                       String event, String correlation, String workflow, String result, String reason,
                       List<String> paths, String join, JsonNode ui,
                       AssignTo assignTo, String goal, PlanAllow allow, PlanLimits limits, ApprovePlan approvePlan,
                       Replan replan) implements JsonSerializable {

    /**
     * Who may take a task node: participants with {@code capability}, of the given kinds ({@code person},
     * {@code agent}, {@code robot}; default person), for whom {@code when} is true. {@code when} is an expression over
     * {@code {input, limits, participant}}, where {@code limits} are the participant's limits for the capability.
     * With {@code waitForFree} true, a task no one can take now waits and is offered again every
     * {@code kin.task-wait-interval} until the node's {@code timeout}; without it the task goes to the role inbox.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AssignTo(String capability, List<String> kinds, String when, Boolean waitForFree) implements JsonSerializable {}

    /** What a plan node's planner may use. Null lists allow nothing of that kind (node types default to the safe set). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanAllow(List<String> nodeTypes, List<PlanTool> tools, List<String> agents, List<String> external,
                            List<String> events, List<String> workflows) implements JsonSerializable {}

    /** A tool a plan may call, with the approval and undo the engine attaches whatever the plan says. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanTool(String tool, PlanApproval approval, String compensate) implements JsonSerializable {}

    /** @param when expression over {@code {args}}, the tool call's arguments; null means always */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanApproval(String when, String role) implements JsonSerializable {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanLimits(Integer maxSteps, Integer maxPlanAttempts, String timeout) implements JsonSerializable {
        public int steps() { return maxSteps == null ? 12 : maxSteps; }
        public int attempts() { return maxPlanAttempts == null ? 3 : maxPlanAttempts; }
    }

    /** A person approves the plan before it runs, when {@code when} (over the node's input) is true or absent. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApprovePlan(String role, String when) implements JsonSerializable {}

    public record Replan(int maxTimes) implements JsonSerializable {}

    public record Branch(String when, String next) implements JsonSerializable {}

    /** @param backoff ISO-8601 duration before the second attempt, doubling each time up to maxBackoff */
    public record RetrySpec(int maxAttempts, String backoff, String maxBackoff) implements JsonSerializable {}

    public String outputPath() {
        return output != null && !output.isBlank() ? output : id;
    }
}
