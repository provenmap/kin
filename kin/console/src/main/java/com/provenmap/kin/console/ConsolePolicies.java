package com.provenmap.kin.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.agent.ToolGrant;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.governance.Autonomy;
import com.provenmap.kin.governance.ControlAction;
import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.governance.PolicyChange;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.Rollout;
import com.provenmap.kin.governance.Target;
import com.provenmap.kin.json.Json;
import org.apache.pekko.cluster.Member;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.PathMatchers;
import org.apache.pekko.http.javadsl.server.Route;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Agents and policies: the console's control pages. */
final class ConsolePolicies extends AllDirectives {

    private final ConsoleApi api;
    private final Console console;

    ConsolePolicies(ConsoleApi api) {
        this.api = api;
        this.console = api.console;
    }

    Route routes(ConsoleApi.Caller c) {
        return concat(
                pathPrefix("agents", () -> concat(
                        pathEnd(() -> get(() -> console.jsonAsync(agents(c)))),
                        pathPrefix(PathMatchers.segment(), type -> concat(
                                pathEnd(() -> get(() -> console.jsonAsync(safe(() -> agent(c, type))))),
                                path("pause", () -> post(() -> api.body(b -> console.jsonAsync(ConsoleApi.outcome(
                                        api.gov.pauseAgent(c.principal(), type, ConsoleApi.text(b, "reason"))))))),
                                path("resume", () -> post(() -> api.body(b -> console.jsonAsync(ConsoleApi.outcome(
                                        api.gov.resumeAgent(c.principal(), type, ConsoleApi.text(b, "reason"))))))),
                                path("rollback", () -> post(() -> api.body(b -> console.jsonAsync(ConsoleApi.outcome(
                                        api.gov.rollbackAgent(c.principal(), type, ConsoleApi.required(b, "version"),
                                                ConsoleApi.text(b, "reason"))))))),
                                path("rollout", () -> post(() -> api.body(b -> console.jsonAsync(safe(() -> rollout(c, type, b)))))))))),
                pathPrefix("policy", () -> concat(
                        pathEnd(() -> get(() -> console.jsonAsync(safe(() -> CompletableFuture.completedFuture(policy(c)))))),
                        path("history", () -> get(() -> parameterOptional("limit", l -> console.jsonAsync(
                                history(c, l.map(Integer::parseInt).orElse(50)))))),
                        path("preview", () -> post(() -> api.body(b -> console.jsonAsync(preview(c, b))))),
                        path("change", () -> post(() -> api.body(b -> console.jsonAsync(safe(() -> change(c, b)))))),
                        path("propose", () -> post(() -> api.body(b -> console.jsonAsync(safe(() -> propose(c, b, false)))))),
                        pathPrefix("proposals", () -> concat(
                                pathEnd(() -> get(() -> console.jsonAsync(safe(() -> proposals(c))))),
                                path(PathMatchers.segment().slash("review"), id -> post(() -> api.body(b -> console.jsonAsync(safe(() ->
                                        ConsoleApi.outcome(api.gov.reviewProposal(c.principal(), id, b.path("approve").asBoolean(false),
                                                ConsoleApi.text(b, "note")))))))),
                                path(PathMatchers.segment().slash("withdraw"), id -> post(() -> api.body(b -> console.jsonAsync(safe(() ->
                                        ConsoleApi.outcome(api.gov.withdrawProposal(c.principal(), id, ConsoleApi.text(b, "reason"))))))))
                        )),
                        path("revert", () -> post(() -> api.body(b -> console.jsonAsync(safe(() -> revert(c, b))))))
                )));
    }

    /** Runs {@code body}, turning an exception it throws into a failed stage, so it gets its proper status. */
    static CompletionStage<JsonNode> safe(java.util.function.Supplier<CompletionStage<JsonNode>> body) {
        try {
            return body.get();
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Policy changes waiting for a second person's review that this caller may review. */
    CompletionStage<JsonNode> pendingReviews(ConsoleApi.Caller c) {
        Principal p = c.principal();
        if (!p.has(com.provenmap.kin.governance.ConsoleRole.POLICY_ADMIN)) {
            return CompletableFuture.completedFuture(Json.mapper().createArrayNode());
        }
        return api.gov.proposals(p).thenApply(list -> {
            ArrayNode a = Json.mapper().createArrayNode();
            for (var pr : list) {
                if (pr.status() != com.provenmap.kin.governance.PolicyProposal.Status.WAITING_REVIEW || pr.by().equals(p.id())) continue;
                a.addObject().put("id", pr.id()).put("summary", String.join("; ", pr.diff())).put("by", pr.by())
                        .put("at", pr.proposedAt().toString());
            }
            return (JsonNode) a;
        }).exceptionally(e -> Json.mapper().createArrayNode());
    }

    /**
     * Applies changes now. With second review on, a change that gives agents more room is refused here; the page
     * sends it for review instead.
     */
    CompletionStage<JsonNode> change(ConsoleApi.Caller c, JsonNode b) {
        List<PolicyChange> changes = changes(b);
        if (console.options.secondReview() && api.gov.loosens(changes)) {
            return CompletableFuture.completedFuture(Json.object().put("done", false).put("needsReview", true)
                    .put("message", "This gives agents more room, so a second person must review it first. Send it for review."));
        }
        return ConsoleApi.outcome(api.gov.changePolicy(c.principal(), changes, b.path("expectedVersion").asLong(-1),
                ConsoleApi.text(b, "reason")));
    }

    /**
     * Sends changes for review, or schedules them, or both. {@code applyAt} is an ISO instant. With
     * {@code alwaysReview} every change waits for a second person, whether or not it gives agents more room.
     */
    CompletionStage<JsonNode> propose(ConsoleApi.Caller c, JsonNode b, boolean alwaysReview) {
        List<PolicyChange> changes = changes(b);
        String at = ConsoleApi.text(b, "applyAt");
        java.time.Instant applyAt;
        try {
            applyAt = at == null ? null : java.time.Instant.parse(at);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("applyAt is not a time: " + at);
        }
        if (applyAt != null && applyAt.isAfter(java.time.Instant.now().plus(Duration.ofDays(366)))) {
            throw new IllegalArgumentException("A change can be scheduled up to a year ahead");
        }
        boolean review = alwaysReview || (console.options.secondReview() && api.gov.loosens(changes));
        return ConsoleApi.outcome(api.gov.proposePolicy(c.principal(), changes, b.path("expectedVersion").asLong(-1),
                ConsoleApi.text(b, "reason"), applyAt, review)).thenApply(out -> askForReview(c, out));
    }

    /**
     * Goes back to version {@code toVersion}. With second review on, a revert that gives agents more room becomes a
     * proposal that waits for a second person.
     */
    CompletionStage<JsonNode> revert(ConsoleApi.Caller c, JsonNode b) {
        long to = b.path("toVersion").asLong(), expected = b.path("expectedVersion").asLong(-1);
        String reason = ConsoleApi.text(b, "reason");
        return console.options.secondReview()
                ? ConsoleApi.outcome(api.gov.revertPolicyOrPropose(c.principal(), to, expected, reason))
                        .thenApply(out -> askForReview(c, out))
                : ConsoleApi.outcome(api.gov.revertPolicy(c.principal(), to, expected, reason));
    }

    /** Tells the notifier when an outcome is a proposal that waits for review. */
    private JsonNode askForReview(ConsoleApi.Caller c, JsonNode out) {
        JsonNode prop = out.path("after");
        if (out.path("done").asBoolean() && "WAITING_REVIEW".equals(prop.path("status").asText())) {
            console.notifier.reviewRequested(new Notifier.Notice("review", prop.path("id").asText(),
                    "Policy change by " + c.principal().id() + " waiting for review", null,
                    "#/policies/reviews/" + prop.path("id").asText(), java.time.Instant.now()));
        }
        return out;
    }

    /** Proposals, newest first, with what this caller may do with each. */
    CompletionStage<JsonNode> proposals(ConsoleApi.Caller c) {
        Principal p = c.principal();
        return api.gov.proposals(p).thenApply(list -> {
            ObjectNode out = Json.object().put("secondReview", console.options.secondReview());
            ArrayNode a = out.putArray("proposals");
            boolean admin = p.has(com.provenmap.kin.governance.ConsoleRole.POLICY_ADMIN);
            for (var pr : list) {
                ObjectNode o = (ObjectNode) Json.toJson(pr);
                boolean waiting = pr.status() == com.provenmap.kin.governance.PolicyProposal.Status.WAITING_REVIEW;
                o.put("mayReview", admin && waiting && !pr.by().equals(p.id()));
                o.put("mayWithdraw", admin && pr.open());
                o.put("own", pr.by().equals(p.id()));
                a.add(o);
            }
            return (JsonNode) out;
        });
    }

    // ------------------------------------------------------------------------------------------- agents

    /** Every agent type the caller may see, with today's numbers. */
    CompletionStage<JsonNode> agents(ConsoleApi.Caller c) {
        Principal p = c.principal();
        Policy policy = api.gov.policyInForce();
        CompletableFuture<Map<String, Integer>> open = openApprovals(c);
        List<CompletableFuture<ObjectNode>> rows = new ArrayList<>();
        for (String type : new java.util.TreeSet<>(api.runtime.registry().types())) {
            if (!api.gov.may(p, ControlAction.VIEW, Target.agent(type))) continue;
            rows.add(row(type, policy));
        }
        return CompletableFuture.allOf(rows.toArray(CompletableFuture[]::new)).thenCombine(open, (v, counts) -> {
            ObjectNode out = Json.object();
            ArrayNode a = out.putArray("agents");
            for (var f : rows) {
                ObjectNode r = f.join();
                r.put("openApprovals", counts.getOrDefault(r.path("type").asText(), 0));
                a.add(r);
            }
            out.put("mayOperate", p.has(com.provenmap.kin.governance.ConsoleRole.OPERATOR));
            return out;
        });
    }

    private CompletableFuture<ObjectNode> row(String type, Policy policy) {
        AgentDefinition def = api.runtime.registry().latest(type).orElse(null);
        var status = api.runtime.agents().status(type).toCompletableFuture().exceptionally(e -> null);
        var usage = api.runtime.agents().dailyUsage(type, LocalDate.now(ZoneOffset.UTC)).toCompletableFuture()
                .exceptionally(e -> null);
        return status.thenCombine(usage, (s, u) -> {
            ObjectNode r = Json.object().put("type", type);
            if (def != null && def.purpose() != null) r.put("purpose", def.purpose());
            boolean paused = s != null && s.paused();
            r.put("state", paused ? "paused" : "running");
            String active = s != null && s.activeVersion() != null ? s.activeVersion() : def == null ? null : def.version();
            r.put("version", active);
            r.put("latest", def == null ? null : def.version());
            Rollout ro = policy.rolloutOf(type);
            if (ro != null) r.putObject("rollout").put("version", ro.version()).put("percent", ro.percent());
            r.put("autonomy", policy.autonomyOf(type).name());
            var day = api.model.agent(type);
            if (paused) r.put("pausedBy", day.pausedBy).put("pausedReason", day.pausedReason);
            r.put("turns", day.turns).put("failed", day.failed);
            long p95 = day.p95();
            if (p95 >= 0) r.put("p95Millis", p95);
            // The budget keeps daily usage only when a daily limit is set; otherwise count the turns this node saw.
            boolean tracked = u != null && (u.tokens() > 0 || u.spend().signum() > 0);
            r.put("tokens", tracked ? u.tokens() : day.tokens).put("spend", plain(tracked ? u.spend() : day.spend));
            Budget b = def == null ? null : api.runtime.services().budgetFor(def);
            if (b != null) {
                if (b.maxSpendPerDay() != null) r.put("spendLimit", plain(b.maxSpendPerDay()));
                if (b.maxTokensPerDay() > 0) r.put("tokenLimit", b.maxTokensPerDay());
            }
            return r;
        });
    }

    /**
     * Open tasks per agent type the caller may see. A number only: a task is scoped by its role, so someone scoped to
     * the agent sees how many wait and not the tasks themselves.
     */
    private CompletableFuture<Map<String, Integer>> openApprovals(ConsoleApi.Caller c) {
        return api.runtime.tasks().pending(null).toCompletableFuture().thenApply(list -> {
            Map<String, Integer> m = new HashMap<>();
            for (var pt : list) {
                String t = pt.details() == null ? null : pt.details().path("agentType").asText(null);
                if (t != null && api.gov.may(c.principal(), ControlAction.VIEW, Target.agent(t))) m.merge(t, 1, Integer::sum);
            }
            return m;
        }).exceptionally(e -> Map.of());
    }

    /** One agent type: its versions, rollout, state, recent turns and effective configuration. */
    CompletionStage<JsonNode> agent(ConsoleApi.Caller c, String type) {
        Principal p = c.principal();
        if (!api.runtime.registry().types().contains(type)) throw new ConsoleApi.NotFound("No agent type " + type);
        if (!api.gov.may(p, ControlAction.VIEW, Target.agent(type))) {
            throw new com.provenmap.kin.governance.NotAllowedException("You may not view agent " + type, true);
        }
        Policy policy = api.gov.policyInForce();
        return row(type, policy).thenCombine(openApprovals(c), (r, counts) -> {
            r.put("openApprovals", counts.getOrDefault(type, 0));
            ArrayNode versions = r.putArray("versions");
            for (String v : api.runtime.registry().versions(type)) {
                api.runtime.registry().get(type, v).ifPresent(d -> versions.add(shape(d, policy)));
            }
            ArrayNode recent = r.putArray("recentTurns");
            for (var t : api.model.recentTurns(type)) {
                ObjectNode o = recent.addObject().put("sessionId", t.sessionId()).put("turnId", t.turnId())
                        .put("status", t.status()).put("tokens", t.tokens()).put("cost", t.cost())
                        .put("failureKind", t.failureKind());
                if (t.startedAt() != null) o.put("startedAt", t.startedAt().toString());
                if (t.finishedAt() != null) o.put("finishedAt", t.finishedAt().toString());
                if (t.startedAt() != null && t.finishedAt() != null) {
                    o.put("millis", Duration.between(t.startedAt(), t.finishedAt()).toMillis());
                }
                if (console.options.viewerUrl() != null) {
                    o.put("viewer", console.options.viewerUrl() + "#/sessions/"
                            + java.net.URLEncoder.encode(type + "|" + t.sessionId(), java.nio.charset.StandardCharsets.UTF_8)
                            .replace("+", "%20"));
                }
            }
            ObjectNode policyFor = r.putObject("policy");
            policyFor.put("autonomy", policy.autonomyOf(type).name());
            policyFor.set("limits", policy.limitsOf(type));
            Budget b = policy.budgetOf(type);
            if (b != null) policyFor.set("budget", Json.toJson(b));
            ObjectNode tools = policyFor.putObject("tools");
            policy.tools().getOrDefault(type, Map.of()).forEach((k, v) -> tools.put(k, v.name()));
            ObjectNode rules = policyFor.putObject("rules");
            policy.rules().getOrDefault(type, Map.of()).forEach((k, v) -> rules.set(k, rule(v)));
            r.put("mayOperate", api.gov.may(p, ControlAction.PAUSE_AGENT, Target.agent(type)));
            r.put("mayChangePolicy", api.gov.may(p, ControlAction.CHANGE_POLICY, Target.agent(type)));
            r.put("policyVersion", policy.version());
            return r;
        });
    }

    /**
     * One version as the console compares versions: prompt, model, budget, tools with their approval rule and the
     * effective approval rule under the current policy, skills, agent calls, and where each part came from.
     */
    private ObjectNode shape(AgentDefinition d, Policy policy) {
        ObjectNode o = Json.object().put("version", d.version());
        if (d.prompt() != null) {
            o.putObject("prompt").put("id", d.prompt().id()).put("version", d.prompt().version())
                    .put("text", d.prompt().text());
        }
        if (d.model() != null) o.putObject("model").put("primary", d.model().primary()).put("fallback", d.model().fallback());
        if (d.budget() != null) o.set("budget", Json.toJson(d.budget()));
        ArrayNode tools = o.putArray("tools");
        List<ToolGrant> grants = new ArrayList<>(d.tools());
        for (var rs : d.resolvedSkills()) {
            api.runtime.services().skills.skill(rs.id(), rs.version()).ifPresent(sk -> {
                for (ToolGrant g : sk.tools()) if (grants.stream().noneMatch(x -> x.tool().equals(g.tool()))) grants.add(g);
            });
        }
        for (ToolGrant g : grants) {
            ApprovalRule declared = g.approval() == null ? ApprovalRule.never() : g.approval();
            ObjectNode t = tools.addObject().put("tool", g.tool());
            t.set("declared", rule(declared));
            t.set("effective", rule(((com.provenmap.kin.governance.internal.PolicyApprovals) api.runtime.services().approvals)
                    .ruleFor(policy, d.type(), g.tool(), declared)));
            var tool = api.runtime.services().tools.get(g.tool()).orElse(null);
            if (tool != null) t.put("readOnly", tool.descriptor().readOnly()).put("description", tool.descriptor().description());
            var sw = policy.switchOf(d.type(), g.tool());
            if (sw != null) t.put("switch", sw.name());
        }
        ArrayNode skills = o.putArray("skills");
        for (var rs : d.resolvedSkills()) {
            ObjectNode s = skills.addObject().put("id", rs.id()).put("version", rs.version()).put("required", rs.required())
                    .put("description", rs.description());
            if (rs.settings() != null) s.set("settings", rs.settings());
        }
        o.set("settings", api.runtime.services().skillSettings(d));
        ArrayNode calls = o.putArray("agentCalls");
        for (var ac : d.agentCalls()) {
            calls.addObject().put("tool", ac.toolName()).put("agentType", ac.agentType()).put("capability", ac.capability());
        }
        o.put("guardrails", d.guardrails().size()).put("hooks", d.hooks().size());
        ObjectNode origins = o.putObject("origins");
        d.origins().forEach(origins::put);
        return o;
    }

    static ObjectNode rule(ApprovalRule r) {
        ObjectNode o = Json.object().put("mode", r.mode().name());
        if (r.condition() != null) o.put("condition", r.condition());
        if (r.role() != null) o.put("role", r.role());
        if (r.timeout() != null) o.put("timeoutSeconds", r.timeout().toSeconds());
        if (r.escalateTo() != null) o.put("escalateTo", r.escalateTo());
        return o;
    }

    CompletionStage<JsonNode> rollout(ConsoleApi.Caller c, String type, JsonNode b) {
        String version = ConsoleApi.text(b, "version");
        int percent = b.path("percent").asInt(100);
        if (version != null && api.runtime.registry().get(type, version).isEmpty()) {
            throw new IllegalArgumentException("Agent " + type + " has no version " + version);
        }
        Rollout r = version == null ? null : new Rollout(version, percent);
        return ConsoleApi.outcome(api.gov.changePolicy(c.principal(), List.of(new PolicyChange.SetRollout(type, r)),
                b.path("expectedVersion").asLong(-1), ConsoleApi.text(b, "reason")));
    }

    // ------------------------------------------------------------------------------------------- policy

    /** The policy in force, the agent types and their declared tools, and which nodes have applied it. */
    JsonNode policy(ConsoleApi.Caller c) {
        Principal p = c.principal();
        Policy policy = api.gov.policy(p);
        ObjectNode out = Json.object().put("version", policy.version());
        out.set("policy", Json.toJson(policy));
        out.put("mayChange", p.has(com.provenmap.kin.governance.ConsoleRole.POLICY_ADMIN));
        out.put("secondReview", console.options.secondReview());
        ArrayNode levels = out.putArray("levels");
        for (Autonomy a : Autonomy.values()) levels.add(a.name());
        ArrayNode agents = out.putArray("agents");
        for (String type : new java.util.TreeSet<>(api.runtime.registry().types())) {
            if (!api.gov.may(p, ControlAction.VIEW, Target.agent(type))) continue;
            AgentDefinition d = api.runtime.registry().latest(type).orElse(null);
            if (d == null) continue;
            ObjectNode a = shape(d, policy).put("type", type).put("autonomy", policy.autonomyOf(type).name())
                    .put("mayChange", api.gov.may(p, ControlAction.CHANGE_POLICY, Target.agent(type)));
            a.remove("prompt");
            a.set("limits", ((com.provenmap.kin.governance.internal.PolicyApprovals) api.runtime.services().approvals)
                    .limits(policy, type));
            a.set("policyLimits", policy.limitsOf(type));
            Budget pb = policy.budgetOf(type);
            if (pb != null) a.set("policyBudget", Json.toJson(pb));
            a.set("versions", Json.mapper().valueToTree(api.runtime.registry().versions(type)));
            agents.add(a);
        }
        out.set("nodes", nodes(policy.version()));
        return out;
    }

    /** The cluster's nodes that are up, and the policy version each said it applied. */
    private ArrayNode nodes(long current) {
        Map<String, Long> seen = api.model.nodePolicy();
        String self = api.runtime.activity().node();
        ArrayNode a = Json.mapper().createArrayNode();
        for (Member m : Cluster.get(api.runtime.system()).state().getMembers()) {
            if (m.status() != MemberStatus.up() && m.status() != MemberStatus.weaklyUp()) continue;
            String addr = m.address().toString();
            Long v = addr.equals(self) ? Long.valueOf(api.gov.policyInForce().version()) : seen.get(addr);
            ObjectNode n = a.addObject().put("node", addr);
            if (v != null) n.put("version", v);
            n.put("current", v != null ? v >= current : current == 0);
        }
        return a;
    }

    CompletionStage<JsonNode> history(ConsoleApi.Caller c, int limit) {
        return api.gov.policyHistory(c.principal(), Math.max(1, Math.min(limit, 500)))
                .thenApply(list -> {
                    ArrayNode a = Json.mapper().createArrayNode();
                    for (var v : list) {
                        ObjectNode o = a.addObject().put("version", v.version()).put("by", v.by()).put("reason", v.reason())
                                .put("at", v.at() == null ? null : v.at().toString());
                        if (v.revertedTo() != null) o.put("revertedTo", v.revertedTo());
                        o.set("diff", Json.mapper().valueToTree(v.diff()));
                        o.set("changes", Json.toJson(v.changes()));
                    }
                    return (JsonNode) Json.object().set("versions", a);
                });
    }

    /** The diff and what the changes would have done to the last {@code days} days of calls. */
    CompletionStage<JsonNode> preview(ConsoleApi.Caller c, JsonNode b) {
        List<PolicyChange> changes = changes(b);
        int days = Math.max(1, Math.min(b.path("days").asInt(7), 30));
        Policy now = api.gov.policy(c.principal());
        Policy after = now;
        for (PolicyChange ch : changes) after = ch.apply(after);
        List<String> diff = Policy.diff(now, after);
        boolean loosens = api.gov.loosens(changes);
        return api.gov.preview(c.principal(), changes, Duration.ofDays(days), api.model.sessionsSeen(), 2000)
                .thenApply(pv -> {
                    ObjectNode out = (ObjectNode) Json.toJson(pv);
                    out.put("days", days).put("version", now.version()).put("loosens", loosens);
                    out.set("diff", Json.mapper().valueToTree(diff));
                    return out;
                });
    }

    static List<PolicyChange> changes(JsonNode b) {
        JsonNode list = b.path("changes");
        if (!list.isArray()) throw new IllegalArgumentException("changes must be a list");
        List<PolicyChange> out = new ArrayList<>();
        for (JsonNode n : list) {
            try {
                out.add(Json.mapper().treeToValue(n, PolicyChange.class));
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
                throw new IllegalArgumentException("Not a policy change: " + n + " (" + e.getMessage() + ")");
            }
        }
        return out;
    }

    private static String plain(BigDecimal b) {
        return b == null ? null : b.stripTrailingZeros().toPlainString();
    }
}
