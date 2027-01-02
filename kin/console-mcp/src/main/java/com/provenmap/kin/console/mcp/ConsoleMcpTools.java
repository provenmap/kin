package com.provenmap.kin.console.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.console.ConsoleOperations;
import com.provenmap.kin.console.mcp.ConsoleMcp.Group;
import com.provenmap.kin.governance.ConsoleRole;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.NotAllowedException;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.RoleGrant;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.tool.Tool;
import com.provenmap.kin.tool.ToolDescriptor;
import com.provenmap.kin.tool.ToolException;
import com.provenmap.kin.tool.ToolInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;

/** The tools: each one reads through {@link ConsoleOperations} or acts through {@link Governance}. */
final class ConsoleMcpTools {

    private static final Logger log = LoggerFactory.getLogger(ConsoleMcpTools.class);

    /** What a tool does for one principal with the call's arguments. */
    interface Run extends BiFunction<Principal, JsonNode, CompletionStage<JsonNode>> {}

    /**
     * One tool.
     *
     * @param role the role a principal needs before the tool is offered to them; {@link Governance} still checks
     *             each call against the principal's scope
     */
    record Def(String name, String description, JsonNode schema, Group group, ConsoleRole role, boolean readOnly,
               boolean idempotent, Run run) {

        /** The tool, acting as {@code who}. */
        Tool bind(Principal who) {
            ToolDescriptor descriptor = new ToolDescriptor(name, description, schema, null, readOnly, idempotent, null);
            return new Tool() {
                @Override
                public ToolDescriptor descriptor() {
                    return descriptor;
                }

                @Override
                public CompletionStage<JsonNode> invoke(ToolInvocation invocation) {
                    CompletionStage<JsonNode> result;
                    try {
                        result = run.apply(who, invocation.arguments() == null ? Json.object() : invocation.arguments());
                    } catch (RuntimeException e) {
                        result = CompletableFuture.failedFuture(e);
                    }
                    return result.handle((value, err) -> {
                        if (err == null) return value;
                        Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                        // What the caller got wrong, or may not do, goes back in words. Anything else is ours.
                        if (e instanceof NotAllowedException || e instanceof IllegalArgumentException
                                || e instanceof IllegalStateException || e instanceof NoSuchElementException
                                || e instanceof java.time.DateTimeException) {
                            throw ToolException.rejected(String.valueOf(e.getMessage()));
                        }
                        log.warn("Console MCP tool {} failed for {}", name, who.id(), e);
                        throw new ToolException(ToolException.Kind.FATAL, "The console could not do this");
                    });
                }
            };
        }
    }

    private final Governance gov;
    private final ConsoleOperations ops;
    private final List<Def> defs = new ArrayList<>();

    ConsoleMcpTools(Governance gov, ConsoleOperations ops) {
        this.gov = gov;
        this.ops = ops;
        read();
        control();
        proposePolicy();
        decideTasks();
        cancelAndSkip();
        changePolicy();
        publishAndErase();
    }

    List<Def> all() {
        return List.copyOf(defs);
    }

    // ------------------------------------------------------------------------------------------- reading

    private void read() {
        read("whoami", "Who these calls act as: the principal's id, role grants, and the tool groups that are on.",
                new Schema(), (p, a) -> done(whoami(p)));
        read("get_home", "What needs someone to act now: open approvals, failed and stuck workflow instances, budgets "
                + "near their limit, paused agents, and people and robots with problems.", new Schema(),
                (p, a) -> ops.home(p));
        read("search", "Finds agents, workflows, workflow instances and participants whose id or name contains the text.",
                new Schema().required("text", "Text to look for"), (p, a) -> ops.search(p, required(a, "text")));
        read("list_approvals", "Open tasks and approvals that wait for a person, oldest first.",
                new Schema().oneOf("view", "mine: those this principal may decide (default). all: every one they may see.",
                        "mine", "all"),
                (p, a) -> ops.approvals(p, text(a, "view")));
        read("get_approval", "One task or approval: what it is for, why it was asked, and what deciding it would do.",
                new Schema().required("taskId", "The task id, from list_approvals"),
                (p, a) -> ops.approval(p, required(a, "taskId")));
        read("list_agents", "Every agent type this principal may see, with today's turns, failures, tokens and spend.",
                new Schema(), (p, a) -> ops.agents(p));
        read("get_agent", "One agent type: its versions, tools, approval rules, budget and recent turns.",
                new Schema().required("agentType", "The agent type"), (p, a) -> ops.agent(p, required(a, "agentType")));
        read("get_policy", "The policy in force (autonomy, approval rules, limits, budgets, switches, rollouts, pauses), "
                + "its version, and which nodes have applied it.", new Schema(), (p, a) -> ops.policy(p));
        read("get_policy_history", "Past policy versions, newest first, with who changed what and why.",
                new Schema().integer("limit", "How many versions, 1 to 500. Default 50."),
                (p, a) -> ops.policyHistory(p, a.path("limit").asInt(50)));
        read("preview_policy_change", "The diff of a set of policy changes and what they would have done to recent "
                + "calls. Changes nothing.",
                changes(new Schema()).integer("days", "How many days of past calls to check, 1 to 30. Default 7."),
                ops::previewPolicy);
        read("list_policy_proposals", "Policy changes that are proposed, scheduled or waiting for review, newest first.",
                new Schema(), (p, a) -> ops.proposals(p));
        read("list_workflows", "The published workflows, with their versions and how many instances are running.",
                new Schema(), (p, a) -> ops.workflows(p));
        read("get_workflow", "One workflow's spec.",
                new Schema().required("workflowId", "The workflow id").integer("version", "A version; the latest without it"),
                (p, a) -> ops.workflow(p, required(a, "workflowId"), a.hasNonNull("version") ? a.get("version").asInt() : null));
        read("validate_workflow", "Checks a workflow spec as publishing would: errors and warnings. Publishes nothing.",
                new Schema().object("spec", "The workflow spec", true), ops::validateWorkflow);
        read("list_instances", "Workflow instances, latest activity first.",
                new Schema().optional("workflow", "Only this workflow id")
                        .optional("status", "Only this status, such as RUNNING, FAILED or COMPLETED; STUCK for running "
                                + "instances with no progress for 30 minutes")
                        .optional("subject", "Only this data subject id")
                        .optional("q", "Only instance ids that contain this text")
                        .number("olderThanHours", "Only instances started more than this many hours ago")
                        .number("newerThanHours", "Only instances started less than this many hours ago")
                        .integer("limit", "How many, 1 to 500. Default 200."),
                (p, a) -> ops.instances(p, query(a, "workflow", "status", "subject", "q", "olderThanHours",
                        "newerThanHours", "limit")));
        read("get_instance", "One workflow instance: its status, each step, the spec it runs and its open tasks.",
                new Schema().required("instanceId", "The workflow instance id"),
                (p, a) -> ops.instance(p, required(a, "instanceId")));
        read("list_participants", "The people, robots, agents and triggers work can go to, with presence and what "
                + "each can do.", new Schema(), (p, a) -> ops.participants(p));
        read("search_audit", "The audit log: who did what to which target, why, and how it ended. Covers the last "
                + "7 days unless from is given.",
                new Schema().optional("from", "Start: a day (YYYY-MM-DD, UTC) or an ISO instant")
                        .optional("to", "End: a day (YYYY-MM-DD, UTC) or an ISO instant. Default now.")
                        .optional("by", "Only actions by this principal id")
                        .optional("action", "Only this action, such as PAUSE_AGENT")
                        .optional("targetKind", "Only this kind of target: agent, session, turn, task, workflow, "
                                + "instance, step, trigger, robot, policy, subject or audit")
                        .optional("target", "Only this target id")
                        .optional("q", "Only entries that contain this text")
                        .integer("limit", "How many, 1 to 5000. Default 200."),
                (p, a) -> ops.audit(p, query(a, "from", "to", "by", "action", "targetKind", "target", "q", "limit")));
    }

    private JsonNode whoami(Principal p) {
        ObjectNode o = Json.object().put("id", p.id()).put("name", p.name()).put("via", p.via())
                .put("payloads", ops.payloads());
        ArrayNode grants = o.putArray("grants");
        for (RoleGrant g : p.grants()) grants.addObject().put("role", g.role().name()).put("scope", g.scope().toString());
        ArrayNode tools = o.putArray("tools");
        for (Def d : defs) if (p.has(d.role())) tools.addObject().put("name", d.name()).put("group", d.group().name());
        return o;
    }

    // ------------------------------------------------------------------------------------------- acting

    private void control() {
        Group g = Group.CONTROL;
        ConsoleRole r = ConsoleRole.OPERATOR;
        Schema agent = new Schema().required("agentType", "The agent type").optional("reason", "Why, for the audit log");
        act(g, r, true, "pause_agent", "Pauses an agent type: it starts no new turns until it is resumed.", agent,
                (p, a) -> gov.pauseAgent(p, required(a, "agentType"), text(a, "reason")));
        act(g, r, true, "resume_agent", "Resumes a paused agent type.", agent,
                (p, a) -> gov.resumeAgent(p, required(a, "agentType"), text(a, "reason")));
        act(g, r, true, "pause_all_agents", "Pauses every agent type, for when something is going wrong across the board.",
                new Schema().required("reason", "Why, for the audit log"),
                (p, a) -> gov.pauseAllAgents(p, required(a, "reason")));
        act(g, r, true, "resume_all_agents", "Resumes every agent type.",
                new Schema().optional("reason", "Why, for the audit log"),
                (p, a) -> gov.resumeAllAgents(p, text(a, "reason")));
        Schema session = new Schema().required("agentType", "The agent type").required("sessionId", "The session id")
                .optional("reason", "Why, for the audit log");
        act(g, r, true, "pause_session", "Pauses one agent session before its next model call.", session,
                (p, a) -> gov.pauseSession(p, required(a, "agentType"), required(a, "sessionId"), text(a, "reason")));
        act(g, r, true, "resume_session", "Resumes a paused agent session.", session,
                (p, a) -> gov.resumeSession(p, required(a, "agentType"), required(a, "sessionId"), text(a, "reason")));
        Schema robot = new Schema().required("robotId", "The robot id").optional("reason", "Why, for the audit log");
        act(g, r, true, "pause_robot", "Stops giving a robot new tasks. The task it has is not interrupted.", robot,
                (p, a) -> gov.pauseRobot(p, required(a, "robotId"), text(a, "reason")));
        act(g, r, true, "resume_robot", "Lets a paused robot take tasks again.", robot,
                (p, a) -> gov.resumeRobot(p, required(a, "robotId"), text(a, "reason")));
        Schema trigger = new Schema().required("trigger", "The trigger's name").optional("reason", "Why, for the audit log");
        act(g, r, true, "pause_trigger", "Pauses a trigger: it starts nothing until it is resumed.", trigger,
                (p, a) -> gov.pauseTrigger(p, required(a, "trigger"), text(a, "reason")));
        act(g, r, true, "resume_trigger", "Resumes a paused trigger.", trigger,
                (p, a) -> gov.resumeTrigger(p, required(a, "trigger"), text(a, "reason")));
        act(g, r, false, "run_trigger_now", "Starts a schedule trigger's workflow or turn now, outside its schedule.",
                trigger, (p, a) -> gov.runTriggerNow(p, required(a, "trigger"), text(a, "reason")));
        act(g, r, false, "retry_step", "Runs a failed or waiting workflow step again.",
                new Schema().required("instanceId", "The workflow instance id")
                        .required("stepKey", "The step's key, from get_instance").required("reason", "Why, for the audit log"),
                (p, a) -> gov.retryStep(p, required(a, "instanceId"), required(a, "stepKey"), required(a, "reason")));
    }

    private void proposePolicy() {
        Group g = Group.PROPOSE_POLICY;
        ConsoleRole r = ConsoleRole.POLICY_ADMIN;
        add(g, r, false, false, "propose_policy_change", "Proposes policy changes. Nothing changes until a second person, "
                + "who is not this principal, approves the proposal in the console. Use preview_policy_change first.",
                changes(new Schema()).required("reason", "Why, for the reviewer and the audit log")
                        .integer("expectedVersion", "The policy version the changes were written against, from "
                                + "get_policy; the proposal is refused if the policy has changed since")
                        .optional("applyAt", "An ISO instant to apply the approved changes at, up to a year ahead"),
                (p, a) -> ops.proposePolicy(p, a, true));
        act(g, r, true, "withdraw_policy_proposal", "Withdraws a policy proposal this principal made.",
                new Schema().required("proposalId", "The proposal id, from list_policy_proposals")
                        .optional("reason", "Why, for the audit log"),
                (p, a) -> {
                    String id = required(a, "proposalId");
                    return gov.proposals(p).thenCompose(list -> {
                        var mine = list.stream().filter(x -> x.id().equals(id)).findFirst()
                                .orElseThrow(() -> new NoSuchElementException("No proposal " + id));
                        if (!mine.by().equals(p.id())) {
                            throw new NotAllowedException("Proposal " + id + " was made by " + mine.by()
                                    + "; only its own proposals can be withdrawn here", true);
                        }
                        return gov.withdrawProposal(p, id, text(a, "reason"));
                    });
                });
    }

    private void decideTasks() {
        Group g = Group.DECIDE_TASKS;
        ConsoleRole r = ConsoleRole.APPROVER;
        Schema task = new Schema().required("taskId", "The task id, from list_approvals");
        add(g, r, false, true, "claim_task", "Claims a task so others see who has it. A task offered to this principal "
                + "is accepted; one in a role's inbox is held for 15 minutes.", task,
                (p, a) -> ops.claim(p, required(a, "taskId")));
        add(g, r, false, false, "decide_task", "Decides a task or approval as this principal. The decision is recorded "
                + "and the waiting agent or workflow continues; it cannot be taken back.",
                new Schema().required("taskId", "The task id, from list_approvals")
                        .required("decision", "One of the decisions get_approval lists for the task, such as APPROVE, "
                                + "REJECT or EDIT_AND_APPROVE")
                        .optional("note", "A note; required to reject, and sent back to the agent as the reason")
                        .object("edits", "For EDIT_AND_APPROVE: the edited tool arguments", false),
                (p, a) -> ops.decide(p, required(a, "taskId"), a));
        act(g, r, false, "decline_task", "Declines a task offered to this principal. It moves on to someone else and "
                + "does not come back.",
                new Schema().required("taskId", "The task id").required("reason", "Why, for the audit log"),
                (p, a) -> gov.declineTask(p, required(a, "taskId"), required(a, "reason")));
        act(g, r, false, "delegate_task", "Hands a task this principal has to another person.",
                new Schema().required("taskId", "The task id")
                        .required("to", "The participant to hand it to, such as person:asha")
                        .optional("reason", "Why, for the audit log"),
                (p, a) -> gov.delegateTask(p, required(a, "taskId"), ParticipantId.parse(required(a, "to")), text(a, "reason")));
        act(g, ConsoleRole.OPERATOR, false, "reassign_task", "Moves an open task to another person, or back to a "
                + "role's inbox. Give a role, a person, or both.",
                new Schema().required("taskId", "The task id").optional("role", "The role whose inbox takes it")
                        .optional("to", "The person to give it to, such as person:asha")
                        .required("reason", "Why, for the audit log"),
                (p, a) -> {
                    String role = text(a, "role");
                    String to = text(a, "to");
                    if (role == null && to == null) throw new IllegalArgumentException("Say who takes the task: a role or a person");
                    ParticipantId who = to == null ? null : to.contains(":") ? ParticipantId.parse(to) : ParticipantId.person(to);
                    return gov.reassignTask(p, required(a, "taskId"), role, who, required(a, "reason"));
                });
    }

    private void cancelAndSkip() {
        Group g = Group.CANCEL_AND_SKIP;
        ConsoleRole r = ConsoleRole.OPERATOR;
        act(g, r, false, "cancel_turn", "Cancels a running agent turn, with the agents it called. It cannot be resumed.",
                new Schema().required("agentType", "The agent type").required("sessionId", "The session id")
                        .required("turnId", "The turn id, from get_agent").required("reason", "Why, for the audit log"),
                (p, a) -> gov.cancelTurn(p, required(a, "agentType"), required(a, "sessionId"), required(a, "turnId"),
                        required(a, "reason")));
        act(g, r, false, "cancel_workflow", "Cancels a workflow instance. It cannot be resumed.",
                new Schema().required("instanceId", "The workflow instance id").required("reason", "Why, for the audit log"),
                (p, a) -> gov.cancelWorkflow(p, required(a, "instanceId"), required(a, "reason")));
        act(g, r, false, "skip_step", "Skips a workflow step and records the given output as its result, so the "
                + "instance goes on without running it.",
                new Schema().required("instanceId", "The workflow instance id")
                        .required("stepKey", "The step's key, from get_instance")
                        .object("output", "The output to record for the step. Default: an empty object.", false)
                        .required("reason", "Why, for the audit log"),
                (p, a) -> gov.skipStep(p, required(a, "instanceId"), required(a, "stepKey"),
                        a.hasNonNull("output") ? a.get("output") : Json.object(), required(a, "reason")));
    }

    private void changePolicy() {
        Group g = Group.CHANGE_POLICY;
        ConsoleRole r = ConsoleRole.POLICY_ADMIN;
        add(g, r, false, false, "change_policy", "Applies policy changes at once. Where the console asks for a second "
                + "review, a change that gives agents more room is not applied and the answer says needsReview.",
                changes(new Schema()).required("reason", "Why, for the audit log")
                        .integer("expectedVersion", "The policy version the changes were written against, from "
                                + "get_policy; refused if the policy has changed since"),
                ops::changePolicy);
        add(g, r, false, false, "revert_policy", "Puts the policy back to an earlier version, as a new version. Where the "
                + "console asks for a second review, a revert that gives agents more room waits for one as a proposal.",
                new Schema().integer("toVersion", "The version to go back to, from get_policy_history", true)
                        .integer("expectedVersion", "The current policy version, from get_policy; refused if it has "
                                + "changed since")
                        .required("reason", "Why, for the audit log"),
                ops::revertPolicy);
        act(g, r, false, "review_policy_proposal", "Approves or rejects a policy proposal someone else made. Approving "
                + "applies it, at once or at its scheduled time.",
                new Schema().required("proposalId", "The proposal id, from list_policy_proposals")
                        .bool("approve", "true to approve, false to reject", true).optional("note", "A note for the proposer"),
                (p, a) -> gov.reviewProposal(p, required(a, "proposalId"), a.path("approve").asBoolean(false), text(a, "note")));
        add(g, r, false, false, "set_rollout", "Sends a share of an agent type's new turns to one of its registered "
                + "versions. Without a version, ends the rollout.",
                new Schema().required("agentType", "The agent type").optional("version", "The version to roll out")
                        .integer("percent", "The share of new turns, 1 to 100. Default 100.")
                        .integer("expectedVersion", "The current policy version, from get_policy; refused if it has "
                                + "changed since")
                        .required("reason", "Why, for the audit log"),
                (p, a) -> ops.rollout(p, required(a, "agentType"), a));
        act(g, ConsoleRole.OPERATOR, false, "rollback_agent", "Makes new turns of an agent type use another of its "
                + "registered versions.",
                new Schema().required("agentType", "The agent type").required("version", "The version to run, from get_agent")
                        .required("reason", "Why, for the audit log"),
                (p, a) -> gov.rollbackAgent(p, required(a, "agentType"), required(a, "version"), required(a, "reason")));
    }

    private void publishAndErase() {
        act(Group.PUBLISH_WORKFLOWS, ConsoleRole.POLICY_ADMIN, false, "publish_workflow", "Publishes a workflow spec as "
                + "a new version. New instances use it; running ones keep theirs. Use validate_workflow first.",
                new Schema().object("spec", "The workflow spec", true).required("reason", "Why, for the audit log"),
                (p, a) -> gov.publishWorkflow(p, a.path("spec"), required(a, "reason")));
        add(Group.ERASE, ConsoleRole.ADMIN, true, true, "preview_erasure", "What erasing a data subject would delete: "
                + "how many payloads, and the sessions and workflow instances that have them. Deletes nothing.",
                new Schema().required("subjectId", "The data subject id"),
                (p, a) -> ops.subjectPreview(p, required(a, "subjectId")));
        act(Group.ERASE, ConsoleRole.ADMIN, false, "erase_subject", "Erases every payload stored for a data subject. "
                + "It cannot be undone.",
                new Schema().required("subjectId", "The data subject id")
                        .required("confirmation", "The subject id again, to confirm")
                        .required("reason", "Why, for the audit log"),
                (p, a) -> gov.erase(p, required(a, "subjectId"), required(a, "confirmation"), required(a, "reason")));
    }

    // ------------------------------------------------------------------------------------------- helpers

    private void read(String name, String description, Schema schema, Run run) {
        add(Group.READ, ConsoleRole.VIEWER, true, true, name, description, schema, run);
    }

    /** A tool that takes an action through {@link Governance} and answers with its outcome. */
    private void act(Group group, ConsoleRole role, boolean idempotent, String name, String description, Schema schema,
                     BiFunction<Principal, JsonNode, CompletionStage<Governance.Outcome>> action) {
        add(group, role, false, idempotent, name, description, schema, (p, a) -> action.apply(p, a).thenApply(o -> {
            ObjectNode out = Json.object().put("done", o.done()).put("message", o.message());
            if (o.after() != null) out.set("after", o.after());
            return (JsonNode) out;
        }));
    }

    private void add(Group group, ConsoleRole role, boolean readOnly, boolean idempotent, String name,
                     String description, Schema schema, Run run) {
        defs.add(new Def(name, description, schema.build(), group, role, readOnly, idempotent, run));
    }

    private static CompletionStage<JsonNode> done(JsonNode value) {
        return CompletableFuture.completedFuture(value);
    }

    private static Schema changes(Schema s) {
        return s.array("changes", "The policy changes. Each is an object with \"change\" naming its kind (autonomy, rule, "
                + "limits, budget, tool, model, assignment, skillSettings, rollout, trigger, robot, approver, hook or "
                + "removeHook) and that kind's fields, written as the same setting appears in get_policy. A null value "
                + "clears a setting.");
    }

    private static String text(JsonNode a, String field) {
        String s = a.path(field).asText(null);
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String required(JsonNode a, String field) {
        String s = text(a, field);
        if (s == null) throw new IllegalArgumentException(field + " is required");
        return s;
    }

    private static Map<String, String> query(JsonNode a, String... fields) {
        Map<String, String> q = new HashMap<>();
        for (String f : fields) {
            String v = text(a, f);
            if (v != null) q.put(f, v);
        }
        return q;
    }

    /** Builds a tool's input schema. */
    private static final class Schema {
        private final ObjectNode properties = Json.object();
        private final ArrayNode required = Json.array();

        Schema required(String name, String description) {
            return property(name, "string", description, true);
        }

        Schema optional(String name, String description) {
            return property(name, "string", description, false);
        }

        Schema integer(String name, String description) {
            return property(name, "integer", description, false);
        }

        Schema integer(String name, String description, boolean needed) {
            return property(name, "integer", description, needed);
        }

        Schema number(String name, String description) {
            return property(name, "number", description, false);
        }

        Schema bool(String name, String description, boolean needed) {
            return property(name, "boolean", description, needed);
        }

        Schema object(String name, String description, boolean needed) {
            return property(name, "object", description, needed);
        }

        Schema array(String name, String description) {
            property(name, "array", description, true);
            ((ObjectNode) properties.get(name)).set("items", Json.object().put("type", "object"));
            return this;
        }

        Schema oneOf(String name, String description, String... values) {
            property(name, "string", description, false);
            ArrayNode e = ((ObjectNode) properties.get(name)).putArray("enum");
            for (String v : values) e.add(v);
            return this;
        }

        private Schema property(String name, String type, String description, boolean needed) {
            properties.set(name, Json.object().put("type", type).put("description", description));
            if (needed) required.add(name);
            return this;
        }

        JsonNode build() {
            ObjectNode s = Json.object().put("type", "object");
            s.set("properties", properties.deepCopy());
            if (!required.isEmpty()) s.set("required", required.deepCopy());
            return s;
        }
    }
}
