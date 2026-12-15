package io.durableagents.workflow;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.internal.JsonSerializable;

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
 *   <tr><td>external</td><td>system, input, output</td></tr>
 *   <tr><td>timer</td><td>duration (ISO-8601) or until (expression giving a timestamp)</td></tr>
 *   <tr><td>event</td><td>event (type), correlation (expression giving the key), output</td></tr>
 *   <tr><td>subflow</td><td>workflow (spec id), input, output</td></tr>
 *   <tr><td>parallel</td><td>paths (node ids that start each branch), join (the join node)</td></tr>
 *   <tr><td>join</td><td>next</td></tr>
 *   <tr><td>end</td><td>result (expression giving the workflow's result)</td></tr>
 *   <tr><td>fail</td><td>reason</td></tr>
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
                       List<String> paths, String join, JsonNode ui) implements JsonSerializable {

    public record Branch(String when, String next) implements JsonSerializable {}

    /** @param backoff ISO-8601 duration before the second attempt, doubling each time up to maxBackoff */
    public record RetrySpec(int maxAttempts, String backoff, String maxBackoff) implements JsonSerializable {}

    public String outputPath() {
        return output != null && !output.isBlank() ? output : id;
    }
}
