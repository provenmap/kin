package com.provenmap.kin.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.Principal;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * What the console's pages read and do, without HTTP: the same JSON the console's {@code /api/v1} returns, for a
 * {@link Principal} the caller has already authenticated. Get one from {@link Console#operations()}.
 *
 * <p>Every method checks the principal's roles as the console does. A stage fails with
 * {@link com.provenmap.kin.governance.NotAllowedException} when the principal may not do it,
 * {@link java.util.NoSuchElementException} when the thing asked for does not exist, and
 * {@link IllegalArgumentException} or {@link IllegalStateException} for a request that makes no sense; each carries
 * a message fit to show.
 *
 * <p>Only the actions that have rules of their own in the console are here (claiming and deciding a task, and
 * changing policy). Every other action is a method of {@link Governance}.
 */
public final class ConsoleOperations {

    private final ConsoleApi api;
    private final boolean payloads;

    ConsoleOperations(ConsoleApi api, boolean payloads) {
        this.api = api;
        this.payloads = payloads;
    }

    /**
     * The same operations, showing tool arguments, results and task details or leaving them out. They can hold
     * personal data, so leave them out when the answers go somewhere that should not have it.
     */
    public ConsoleOperations withPayloads(boolean on) {
        return new ConsoleOperations(api, on);
    }

    /** True when tool arguments, results and task details are shown. */
    public boolean payloads() {
        return payloads;
    }

    private ConsoleApi.Caller caller(Principal p) {
        return new ConsoleApi.Caller(p, "operations:" + p.id(), payloads);
    }

    private static CompletionStage<JsonNode> run(Supplier<CompletionStage<JsonNode>> body) {
        try {
            return body.get();
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    // ------------------------------------------------------------------------------------------- reading

    /** Only what needs someone to act: open approvals, failed and stuck instances, budgets, pauses. */
    public CompletionStage<JsonNode> home(Principal p) {
        return run(() -> api.home(caller(p)));
    }

    /** The agents, workflows, instances, people and robots the principal may see whose id or name contains the text. */
    public CompletionStage<JsonNode> search(Principal p, String text) {
        return run(() -> api.search(caller(p), text == null ? "" : text));
    }

    /** Open tasks and approvals, oldest first: {@code mine} for those the principal may decide, {@code all} otherwise. */
    public CompletionStage<JsonNode> approvals(Principal p, String view) {
        return run(() -> api.approvals(caller(p), "all".equals(view) ? "all" : "mine"));
    }

    /** One task or approval with what is needed to decide it. */
    public CompletionStage<JsonNode> approval(Principal p, String taskId) {
        return run(() -> api.approval(caller(p), taskId));
    }

    /** Every agent type the principal may see, with today's numbers. */
    public CompletionStage<JsonNode> agents(Principal p) {
        return run(() -> api.policies.agents(caller(p)));
    }

    /** One agent type: its versions, tools, policy and recent turns. */
    public CompletionStage<JsonNode> agent(Principal p, String agentType) {
        return run(() -> api.policies.agent(caller(p), agentType));
    }

    /** The policy in force and which nodes have applied it. */
    public CompletionStage<JsonNode> policy(Principal p) {
        return run(() -> CompletableFuture.completedFuture(api.policies.policy(caller(p))));
    }

    /** Past policy versions, newest first. */
    public CompletionStage<JsonNode> policyHistory(Principal p, int limit) {
        return run(() -> api.policies.history(caller(p), limit));
    }

    /**
     * The diff of {@code body.changes} and what they would have done to the last {@code body.days} days of calls.
     * Changes nothing.
     */
    public CompletionStage<JsonNode> previewPolicy(Principal p, JsonNode body) {
        return run(() -> api.policies.preview(caller(p), body));
    }

    /** Policy proposals, newest first, with what the principal may do with each. */
    public CompletionStage<JsonNode> proposals(Principal p) {
        return run(() -> api.policies.proposals(caller(p)));
    }

    /** The published workflows the principal may see. */
    public CompletionStage<JsonNode> workflows(Principal p) {
        return run(() -> api.ops.workflows(p));
    }

    /** One workflow's spec; {@code version} null for the latest. */
    public CompletionStage<JsonNode> workflow(Principal p, String workflowId, Integer version) {
        return run(() -> api.ops.spec(p, workflowId, version));
    }

    /**
     * Checks {@code body.spec} as publishing would, and publishes nothing. A scoped principal needs to be able to
     * publish that workflow.
     */
    public CompletionStage<JsonNode> validateWorkflow(Principal p, JsonNode body) {
        return run(() -> api.ops.validate(p, body));
    }

    /**
     * The workflow instances the principal may see, latest activity first. {@code query} may hold {@code workflow},
     * {@code status}, {@code subject}, {@code q}, {@code olderThanHours}, {@code newerThanHours} and {@code limit}.
     */
    public CompletionStage<JsonNode> instances(Principal p, Map<String, String> query) {
        return run(() -> api.ops.instances(p, query == null ? Map.of() : query));
    }

    /** One workflow instance: its status and steps, its spec and its open tasks. */
    public CompletionStage<JsonNode> instance(Principal p, String instanceId) {
        return run(() -> api.ops.instance(p, instanceId));
    }

    /** People, robots, agents and triggers, with presence and what each can do. Needs a role without a scope. */
    public CompletionStage<JsonNode> participants(Principal p) {
        return run(() -> api.ops.participants(p));
    }

    /**
     * Audit entries the principal may see. {@code query} may hold {@code from} and {@code to} (a day or an instant),
     * {@code by}, {@code action}, {@code targetKind}, {@code target}, {@code q} and {@code limit}; without
     * {@code from} it covers the last 7 days. With payloads left out, so is the state before and after of entries about
     * sessions, tasks and workflow instances.
     */
    public CompletionStage<JsonNode> audit(Principal p, Map<String, String> query) {
        return run(() -> api.ops.audit(p, query == null ? Map.of() : query).thenApply(l -> api.ops.auditJson(l, payloads)));
    }

    /** What erasing a data subject would delete. Needs the admin role. */
    public CompletionStage<JsonNode> subjectPreview(Principal p, String subjectId) {
        return run(() -> api.ops.subjectPreview(p, subjectId));
    }

    // ------------------------------------------------------------------------------------------- acting

    /** Claims a task so others see who has it; a task offered to the principal is accepted. */
    public CompletionStage<JsonNode> claim(Principal p, String taskId) {
        return run(() -> api.claim(caller(p), taskId));
    }

    /**
     * Decides a task. {@code body} holds {@code decision}, and {@code note} (required to reject) and {@code edits}
     * (required to edit and approve).
     */
    public CompletionStage<JsonNode> decide(Principal p, String taskId, JsonNode body) {
        return run(() -> api.decide(caller(p), taskId, body));
    }

    /**
     * Applies {@code body.changes} to the policy now. With second review on, a change that gives agents more room is
     * not applied and the answer says {@code needsReview}.
     */
    public CompletionStage<JsonNode> changePolicy(Principal p, JsonNode body) {
        return run(() -> api.policies.change(caller(p), body));
    }

    /**
     * Goes back to policy version {@code body.toVersion}. With second review on, a revert that gives agents more room is
     * not applied: it becomes a proposal that waits for a second person.
     */
    public CompletionStage<JsonNode> revertPolicy(Principal p, JsonNode body) {
        return run(() -> api.policies.revert(caller(p), body));
    }

    /**
     * Proposes {@code body.changes}, to apply at {@code body.applyAt} or after a second person's review. With
     * {@code alwaysReview} the changes always wait for a second person, who cannot be the principal; without it the
     * console's own rule applies, and changes that need neither a review nor a time apply at once.
     */
    public CompletionStage<JsonNode> proposePolicy(Principal p, JsonNode body, boolean alwaysReview) {
        return run(() -> api.policies.propose(caller(p), body, alwaysReview));
    }

    /** Sends a share of an agent type's new turns to {@code body.version}; without a version, ends the rollout. */
    public CompletionStage<JsonNode> rollout(Principal p, String agentType, JsonNode body) {
        return run(() -> api.policies.rollout(caller(p), agentType, body));
    }
}
