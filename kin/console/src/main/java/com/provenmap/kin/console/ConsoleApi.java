package com.provenmap.kin.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.governance.ConsoleRole;
import com.provenmap.kin.governance.ControlAction;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.RoleGrant;
import com.provenmap.kin.governance.Target;
import com.provenmap.kin.inbox.HumanTask;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.participant.Presence;
import com.provenmap.kin.replay.JournalReader;
import com.provenmap.kin.replay.Replay;
import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.PathMatchers;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The console's JSON API under {@code /api/v1}. Every action goes through {@link Governance}. */
final class ConsoleApi extends AllDirectives {

    /**
     * The signed-in principal, their session id (for the CSRF token), and whether they are shown tool arguments,
     * results and task details.
     */
    record Caller(Principal principal, String sid, boolean payloads) {}

    /** An instance with no progress for this long is listed as stuck. */
    static final Duration STUCK = Duration.ofMinutes(30);

    static final class NotFound extends java.util.NoSuchElementException {
        NotFound(String message) {
            super(message);
        }
    }

    final Console console;
    final Kin runtime;
    final Governance gov;
    final ConsoleReadModel model;
    final JournalReader journal;
    final ConsolePolicies policies;
    final ConsoleOps ops;

    ConsoleApi(Console console) {
        this.console = console;
        this.runtime = console.runtime;
        this.gov = com.provenmap.kin.governance.Governance.of(runtime);
        this.model = console.model;
        this.journal = new JournalReader(runtime.system());
        this.policies = new ConsolePolicies(this);
        this.ops = new ConsoleOps(this);
        // Tell the notifier about new tasks. Only ids, titles and roles: no payloads.
        model.onChange(c -> {
            if ("approvals".equals(c.topic()) && "TaskOpened".equals(c.kind())) {
                runtime.tasks().get(c.id()).thenAccept(st -> {
                    if (st == null || st.task() == null) return;
                    HumanTask t = st.task();
                    console.notifier.approvalWaiting(new Notifier.Notice("approval", t.taskId(), t.title(), t.role(),
                            "#/approvals/" + t.taskId(), t.createdAt()));
                });
            }
            if ("workflows".equals(c.topic()) && "WorkflowFailed".equals(c.kind())) {
                ConsoleReadModel.Instance i = model.instance(c.id());
                console.notifier.alert(new Notifier.Notice("workflow-failed", c.id(),
                        "Workflow instance " + c.id() + (i != null && i.workflowId() != null ? " (" + i.workflowId() + ")" : "") + " failed",
                        null, "#/workflows/" + c.id(), Instant.now()));
            }
            if ("agents".equals(c.topic()) && ("TurnCompleted".equals(c.kind()) || "TurnFailed".equals(c.kind()))) {
                budgetAlert(c.id());
            }
            if ("agents".equals(c.topic()) && "AgentPaused".equals(c.kind())) {
                console.notifier.alert(new Notifier.Notice("agent-paused", c.id() + "@" + Instant.now().getEpochSecond(),
                        "Agent " + c.id() + " was paused", null, "#/agents/" + c.id(), Instant.now()));
            }
        });
    }

    private final java.util.Set<String> budgetAlerted = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Tells the notifier, once a day per agent, when an agent has used 80% or more of a daily budget. */
    private void budgetAlert(String agentType) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String key = agentType + "@" + today;
        if (budgetAlerted.contains(key)) return;
        AgentDefinition def = runtime.registry().latest(agentType).orElse(null);
        if (def == null) return;
        var budget = runtime.services().budgetFor(def);
        if (budget == null || !budget.hasDailyLimit()) return;
        runtime.agents().dailyUsage(agentType, today).thenAccept(u -> {
            double pct = 0;
            if (budget.maxTokensPerDay() > 0) pct = Math.max(pct, 100.0 * u.tokens() / budget.maxTokensPerDay());
            if (budget.maxSpendPerDay() != null && budget.maxSpendPerDay().signum() > 0) {
                pct = Math.max(pct, u.spend().multiply(BigDecimal.valueOf(100))
                        .divide(budget.maxSpendPerDay(), 2, java.math.RoundingMode.HALF_UP).doubleValue());
            }
            if (pct >= 80 && budgetAlerted.add(key)) {
                if (budgetAlerted.size() > 10_000) budgetAlerted.clear();
                console.notifier.alert(new Notifier.Notice("budget", key, "Agent " + agentType + " has used "
                        + Math.round(pct) + "% of its daily budget", null, "#/agents/" + agentType, Instant.now()));
            }
        });
    }

    Route routes(Caller c) {
        return concat(
                path("me", () -> get(() -> console.json(me(c)))),
                path("home", () -> get(() -> console.jsonAsync(home(c)))),
                path("search", () -> get(() -> parameterOptional("q", q -> console.jsonAsync(search(c, q.orElse("")))))),
                pathPrefix("approvals", () -> concat(
                        pathEnd(() -> get(() -> parameterOptional("view", v -> console.jsonAsync(approvals(c, v.orElse("mine")))))),
                        path("bulk", () -> post(() -> body(b -> console.jsonAsync(bulk(c, b))))),
                        pathPrefix(PathMatchers.segment(), id -> concat(
                                pathEnd(() -> get(() -> console.jsonAsync(approval(c, id)))),
                                path("claim", () -> post(() -> console.jsonAsync(claim(c, id)))),
                                path("decide", () -> post(() -> body(b -> console.jsonAsync(decide(c, id, b))))),
                                path("decline", () -> post(() -> body(b -> console.jsonAsync(outcome(
                                        gov.declineTask(c.principal(), id, text(b, "reason"))))))),
                                path("delegate", () -> post(() -> body(b -> console.jsonAsync(outcome(gov.delegateTask(
                                        c.principal(), id, ParticipantId.parse(required(b, "to")), text(b, "reason"))))))))))),
                policies.routes(c),
                ops.routes(c));
    }

    Route body(Function<JsonNode, Route> inner) {
        return entity(Unmarshaller.entityToString(), s -> {
            JsonNode b;
            try {
                b = s == null || s.isBlank() ? Json.object() : Json.parse(s);
            } catch (RuntimeException e) {
                return console.error(org.apache.pekko.http.javadsl.model.StatusCodes.BAD_REQUEST, "The body is not JSON");
            }
            try {
                return inner.apply(b);
            } catch (RuntimeException e) {
                return console.jsonAsync(CompletableFuture.failedFuture(e));
            }
        });
    }

    static String text(JsonNode b, String field) {
        String s = b.path(field).asText(null);
        return s == null || s.isBlank() ? null : s.trim();
    }

    static String required(JsonNode b, String field) {
        String s = text(b, field);
        if (s == null) throw new IllegalArgumentException(field + " is required");
        return s;
    }

    static CompletionStage<JsonNode> outcome(CompletionStage<Governance.Outcome> o) {
        return o.thenApply(x -> {
            ObjectNode out = Json.object().put("done", x.done()).put("message", x.message());
            if (x.after() != null) out.set("after", x.after());
            return out;
        });
    }

    // ------------------------------------------------------------------------------------------- me

    JsonNode me(Caller c) {
        Principal p = c.principal();
        ObjectNode o = Json.object().put("id", p.id()).put("name", p.name()).put("csrf", console.csrf(c))
                .put("title", console.options.title()).put("auth", console.auth.kind().name())
                .put("showPayloads", console.options.showPayloads());
        ArrayNode grants = o.putArray("grants");
        for (RoleGrant g : p.grants()) grants.addObject().put("role", g.role().name()).put("scope", g.scope().toString());
        ObjectNode can = o.putObject("can");
        can.put("approve", p.has(ConsoleRole.APPROVER)).put("operate", p.has(ConsoleRole.OPERATOR))
                .put("policy", p.has(ConsoleRole.POLICY_ADMIN)).put("admin", p.has(ConsoleRole.ADMIN));
        return o;
    }

    // ------------------------------------------------------------------------------------------- home

    /** Only what needs someone to act. */
    CompletionStage<JsonNode> home(Caller c) {
        Principal p = c.principal();
        ObjectNode out = Json.object();
        CompletableFuture<JsonNode> approvals = approvals(c, "mine").toCompletableFuture();
        CompletableFuture<ArrayNode> budgets = budgets(p).toCompletableFuture();
        CompletableFuture<ArrayNode> paused = pausedAgents(p).toCompletableFuture();
        CompletableFuture<ObjectNode> participants = participantProblems(p).toCompletableFuture();
        CompletableFuture<JsonNode> reviews = policies.pendingReviews(c).toCompletableFuture();
        return CompletableFuture.allOf(approvals, budgets, paused, participants, reviews).thenApply(v -> {
            JsonNode a = approvals.join();
            ObjectNode ap = out.putObject("approvals").put("count", a.path("items").size());
            ArrayNode oldest = ap.putArray("oldest");
            for (int i = 0; i < Math.min(5, a.path("items").size()); i++) oldest.add(a.path("items").get(i));
            ArrayNode failed = out.putArray("failed");
            for (var i : model.failedSince(Instant.now().minus(Duration.ofHours(24)))) {
                if (!gov.may(p, ControlAction.VIEW, Target.instance(i.id(), i.workflowId()))) continue;
                if (failed.size() < 10) failed.add(instanceJson(i));
            }
            ArrayNode stuck = out.putArray("stuck");
            for (var i : model.stuck(STUCK)) {
                if (!gov.may(p, ControlAction.VIEW, Target.instance(i.id(), i.workflowId()))) continue;
                if (stuck.size() < 10) stuck.add(instanceJson(i));
            }
            out.set("budgets", budgets.join());
            out.set("paused", paused.join());
            out.set("people", participants.join().path("people"));
            out.set("robots", participants.join().path("robots"));
            out.set("reviews", reviews.join());
            boolean nothing = ap.path("count").asInt() == 0 && failed.isEmpty() && stuck.isEmpty()
                    && out.path("budgets").isEmpty() && out.path("paused").isEmpty() && out.path("people").isEmpty()
                    && out.path("robots").isEmpty() && out.path("reviews").isEmpty();
            out.put("nothing", nothing).put("readModelLoaded", model.loaded());
            return out;
        });
    }

    static ObjectNode instanceJson(ConsoleReadModel.Instance i) {
        ObjectNode o = Json.object().put("id", i.id()).put("workflowId", i.workflowId()).put("status", i.status())
                .put("subjectId", i.subjectId()).put("startedBy", i.startedBy()).put("step", i.step()).put("failure", i.failure());
        if (i.startedAt() != null) o.put("startedAt", i.startedAt().toString());
        if (i.lastAt() != null) o.put("lastAt", i.lastAt().toString());
        if (i.finishedAt() != null) o.put("finishedAt", i.finishedAt().toString());
        return o;
    }

    /** Agents at 80% or more of a daily budget. */
    CompletionStage<ArrayNode> budgets(Principal p) {
        List<CompletableFuture<JsonNode>> fs = new ArrayList<>();
        for (String type : runtime.registry().types()) {
            if (!gov.may(p, ControlAction.VIEW, Target.agent(type))) continue;
            AgentDefinition def = runtime.registry().latest(type).orElse(null);
            if (def == null) continue;
            var budget = runtime.services().budgetFor(def);
            if (!budget.hasDailyLimit()) continue;
            fs.add(runtime.agents().dailyUsage(type, LocalDate.now(ZoneOffset.UTC)).toCompletableFuture().thenApply(u -> {
                double pct = 0;
                if (budget.maxTokensPerDay() > 0) pct = Math.max(pct, 100.0 * u.tokens() / budget.maxTokensPerDay());
                if (budget.maxSpendPerDay() != null && budget.maxSpendPerDay().signum() > 0) {
                    pct = Math.max(pct, u.spend().multiply(BigDecimal.valueOf(100))
                            .divide(budget.maxSpendPerDay(), 2, java.math.RoundingMode.HALF_UP).doubleValue());
                }
                if (pct < 80) return null;
                ObjectNode o = Json.object().put("agentType", type).put("percent", Math.round(pct))
                        .put("tokens", u.tokens()).put("spend", u.spend().toPlainString());
                if (budget.maxTokensPerDay() > 0) o.put("tokenLimit", budget.maxTokensPerDay());
                if (budget.maxSpendPerDay() != null) o.put("spendLimit", budget.maxSpendPerDay().toPlainString());
                return (JsonNode) o;
            }).exceptionally(e -> null));
        }
        return CompletableFuture.allOf(fs.toArray(CompletableFuture[]::new)).thenApply(v -> {
            ArrayNode a = Json.mapper().createArrayNode();
            fs.stream().map(CompletableFuture::join).filter(java.util.Objects::nonNull).forEach(a::add);
            return a;
        });
    }

    CompletionStage<ArrayNode> pausedAgents(Principal p) {
        List<CompletableFuture<JsonNode>> fs = new ArrayList<>();
        for (String type : runtime.registry().types()) {
            if (!gov.may(p, ControlAction.VIEW, Target.agent(type))) continue;
            fs.add(runtime.agents().status(type).toCompletableFuture().thenApply(s -> {
                if (!s.paused()) return null;
                var day = model.agent(type);
                return (JsonNode) Json.object().put("agentType", type).put("by", day.pausedBy).put("reason", day.pausedReason);
            }).exceptionally(e -> null));
        }
        return CompletableFuture.allOf(fs.toArray(CompletableFuture[]::new)).thenApply(v -> {
            ArrayNode a = Json.mapper().createArrayNode();
            fs.stream().map(CompletableFuture::join).filter(java.util.Objects::nonNull).forEach(a::add);
            return a;
        });
    }

    /** People and robots have no scope of their own, so only a role without a scope covers them. */
    boolean seesParticipants(Principal p) {
        return gov.may(p, ControlAction.VIEW, Target.policy());
    }

    /**
     * People with open tasks who are away or offline; robots that faulted or went offline. Empty for who may not see
     * participants.
     */
    CompletionStage<ObjectNode> participantProblems(Principal p) {
        if (!seesParticipants(p)) {
            ObjectNode none = Json.object();
            none.putArray("people");
            none.putArray("robots");
            return CompletableFuture.completedFuture(none);
        }
        var regs = runtime.directory().find(null, null).toCompletableFuture();
        var robots = runtime.robots().all().toCompletableFuture().exceptionally(e -> List.of());
        return regs.thenCombine(robots, (rs, rv) -> {
            ObjectNode out = Json.object();
            ArrayNode people = out.putArray("people");
            for (var r : rs) {
                if (r.id().kind() != ParticipantId.Kind.PERSON) continue;
                Presence pr = runtime.directory().presence(r.id());
                long open = runtime.directory().workload(r.id());
                if (open > 0 && (pr.state() == Presence.State.OFFLINE || pr.state() == Presence.State.AWAY)) {
                    ObjectNode o = people.addObject().put("id", r.id().toString()).put("presence", pr.state().name()).put("open", open);
                    runtime.services().people.find(r.id().id()).ifPresent(x -> o.put("name", x.displayName()));
                }
            }
            ArrayNode bots = out.putArray("robots");
            for (var v : rv) {
                boolean fault = "FAULT".equals(v.taskStatus());
                if (!v.online() || fault) {
                    bots.addObject().put("id", v.id()).put("type", v.type()).put("problem", !v.online() ? "offline" : "faulted")
                            .put("since", v.stateAt() == null ? null : v.stateAt().toString());
                }
            }
            return out;
        });
    }

    // ------------------------------------------------------------------------------------------- approvals

    /**
     * Open tasks and approvals: {@code mine} lists those the caller may decide, {@code all} everything they may see.
     * Oldest first.
     */
    CompletionStage<JsonNode> approvals(Caller c, String view) {
        Principal p = c.principal();
        return runtime.tasks().pending(null).thenCompose(list -> {
            List<CompletableFuture<JsonNode>> items = new ArrayList<>();
            for (PendingTask pt : list) {
                HumanTask t = pt.task();
                BigDecimal amount = amountOf(pt.details());
                Target target = Target.task(t.taskId(), t.role(), amount);
                boolean may = gov.may(p, ControlAction.DECIDE_TASK, target);
                if ("mine".equals(view) ? !may : !gov.may(p, ControlAction.VIEW, target)) continue;
                items.add(runtime.tasks().get(t.taskId()).toCompletableFuture()
                        .thenApply(st -> (JsonNode) item(pt, st == null || st.acceptedBy() == null ? model.claimOf(t.taskId())
                                : st.acceptedBy().toString(), may, amount, c.payloads()))
                        .exceptionally(e -> item(pt, model.claimOf(t.taskId()), may, amount, c.payloads())));
            }
            return CompletableFuture.allOf(items.toArray(CompletableFuture[]::new)).thenApply(v -> {
                ObjectNode out = Json.object().put("view", view);
                ArrayNode a = out.putArray("items");
                items.stream().map(CompletableFuture::join).forEach(a::add);
                return out;
            });
        });
    }

    private ObjectNode item(PendingTask pt, String claimedBy, boolean may, BigDecimal amount, boolean payloads) {
        HumanTask t = pt.task();
        JsonNode d = pt.details() == null ? Json.object() : pt.details();
        ObjectNode o = Json.object().put("id", t.taskId()).put("kind", t.kind().name()).put("title", t.title())
                .put("role", t.role()).put("source", t.source()).put("subjectId", t.subjectId())
                .put("createdAt", t.createdAt() == null ? null : t.createdAt().toString())
                .put("deadline", t.deadline() == null ? null : t.deadline().toString())
                .put("assignee", t.assignee() == null ? null : t.assignee().toString())
                .put("claimedBy", claimedBy)
                .put("agentType", d.path("agentType").asText(null)).put("tool", d.path("tool").asText(null))
                .put("mayDecide", may);
        if (amount != null) o.put("amount", amount.toPlainString());
        if (d.has("rule")) o.put("ruleKey", d.path("tool").asText("") + "|" + d.path("rule").path("mode").asText("")
                + "|" + d.path("rule").path("condition").asText(""));
        ArrayNode decisions = o.putArray("decisions");
        for (Decision.Kind k : t.allowedDecisions() == null ? List.<Decision.Kind>of() : t.allowedDecisions()) decisions.add(k.name());
        if (payloads) {
            if (d.has("args")) o.set("args", d.path("args"));
            o.put("summary", summary(d.path("args")));
        }
        return o;
    }

    /** A call's arguments in one line: "amount 120 · orderId R-1". */
    static String summary(JsonNode args) {
        if (args == null || !args.isObject()) return "";
        List<String> parts = new ArrayList<>();
        args.properties().forEach(e -> {
            JsonNode v = e.getValue();
            String s = v.isNumber() ? v.decimalValue().stripTrailingZeros().toPlainString() : v.isValueNode() ? v.asText() : v.toString();
            parts.add(e.getKey() + " " + (s.length() > 40 ? s.substring(0, 39) + "…" : s));
        });
        return String.join(", ", parts);
    }

    static BigDecimal amountOf(JsonNode details) {
        if (details == null) return null;
        JsonNode a = details.path("args").path("amount");
        if (a.isNumber()) return a.decimalValue().stripTrailingZeros();
        if (a.isTextual()) {
            try {
                return new BigDecimal(a.asText()).stripTrailingZeros();
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** One task with everything needed to decide it. */
    CompletionStage<JsonNode> approval(Caller c, String id) {
        Principal p = c.principal();
        return runtime.tasks().get(id).thenCompose(st -> {
            if (st == null || st.task() == null) throw new NotFound("No task " + id);
            HumanTask t = st.task();
            CompletionStage<java.util.Optional<JsonNode>> details = t.detailsRef() == null
                    ? CompletableFuture.completedFuture(java.util.Optional.empty())
                    : runtime.services().payloads.get(t.detailsRef());
            return details.thenCompose(dOpt -> {
                JsonNode d = dOpt.orElse(Json.object());
                BigDecimal amount = amountOf(d);
                Target target = Target.task(id, t.role(), amount);
                if (!gov.may(p, ControlAction.VIEW, target)) throw new com.provenmap.kin.governance.NotAllowedException(
                        p.id() + " may not see task " + id, true);
                ObjectNode out = Json.object().put("id", id).put("kind", t.kind().name()).put("title", t.title())
                        .put("role", t.role()).put("source", t.source()).put("subjectId", t.subjectId())
                        .put("open", st.open()).put("closedBy", st.closedBy())
                        .put("claimedBy", st.acceptedBy() == null ? model.claimOf(id) : st.acceptedBy().toString())
                        .put("assignee", t.assignee() == null ? null : t.assignee().toString())
                        .put("delegate", st.delegate() == null ? null : st.delegate().toString())
                        .put("createdAt", t.createdAt() == null ? null : t.createdAt().toString())
                        .put("deadline", t.deadline() == null ? null : t.deadline().toString());
                if (amount != null) out.put("amount", amount.toPlainString());
                ArrayNode decisions = out.putArray("decisions");
                for (Decision.Kind k : t.allowedDecisions() == null ? List.<Decision.Kind>of() : t.allowedDecisions()) decisions.add(k.name());
                ObjectNode may = out.putObject("may");
                may.put("decide", gov.may(p, ControlAction.DECIDE_TASK, target))
                        .put("delegate", gov.may(p, ControlAction.DELEGATE_TASK, target))
                        .put("reassign", gov.may(p, ControlAction.REASSIGN_TASK, target));
                String agentType = d.path("agentType").asText(null);
                String tool = d.path("tool").asText(null);
                out.put("agentType", agentType).put("sessionId", d.path("sessionId").asText(null)).put("tool", tool)
                        .put("toolDescription", d.path("toolDescription").asText(null));
                out.put("why", why(d, agentType));
                ObjectNode effects = out.putObject("effects");
                effects(t, d, effects);
                if (agentType != null) out.put("autonomy", gov.policyInForce().autonomyOf(agentType).name());
                boolean show = c.payloads();
                out.put("payloadsShown", show);
                if (show) {
                    out.set("args", d.path("args"));
                    out.put("reason", d.path("reason").asText(null));
                    out.set("details", d);
                    if (tool != null) runtime.tools().get(tool).ifPresent(x -> {
                        if (x.descriptor().inputSchema() != null) out.set("inputSchema", x.descriptor().inputSchema());
                    });
                }
                if (!show || agentType == null || !d.hasNonNull("turnId")) return CompletableFuture.completedFuture((JsonNode) out);
                return dataUsed(agentType, d.path("sessionId").asText(), d.path("turnId").asText(),
                        d.path("toolCallId").asText(null)).thenApply(used -> {
                    out.set("dataUsed", used);
                    return (JsonNode) out;
                }).exceptionally(e -> out);
            });
        });
    }

    private static final Pattern NAME = Pattern.compile("\\b(args|limits|settings)\\.([A-Za-z_][A-Za-z0-9_]*)");

    /** Why a person is asked, in words: the rule, the condition and the values it compared. */
    String why(JsonNode d, String agentType) {
        JsonNode rule = d.path("rule");
        String tool = d.path("tool").asText("this tool");
        String agent = agentType == null ? "the agent" : agentType;
        return switch (rule.path("mode").asText("")) {
            case "ALWAYS_ASK" -> "Asked because " + tool + " always needs approval for " + agent + ".";
            case "PROPOSE_ONLY" -> agent + " may only propose " + tool + "; a person carries it out.";
            case "ASK_ABOVE_LIMIT" -> {
                String cond = rule.path("condition").asText("");
                List<String> values = new ArrayList<>();
                Set<String> seen = new LinkedHashSet<>();
                Matcher m = NAME.matcher(cond);
                while (m.find()) {
                    if (!seen.add(m.group())) continue;
                    JsonNode v = switch (m.group(1)) {
                        case "args" -> d.path("args").path(m.group(2));
                        case "limits" -> rule.path("limits").path(m.group(2));
                        case "settings" -> rule.path("settings").path(m.group(2));
                        default -> com.fasterxml.jackson.databind.node.MissingNode.getInstance();
                    };
                    if (!v.isMissingNode()) values.add(m.group(2) + " is " + (v.isNumber()
                            ? v.decimalValue().stripTrailingZeros().toPlainString() : v.isValueNode() ? v.asText() : v.toString()));
                }
                yield "Asked because the rule " + cond + " was true" + (values.isEmpty() ? "" : ": " + String.join(", ", values)) + ".";
            }
            default -> d.has("rule") ? "Asked by the rule for " + tool + "." : "A task for the " + d.path("role").asText("role") + " inbox.";
        };
    }

    private static void effects(HumanTask t, JsonNode d, ObjectNode e) {
        String tool = d.path("tool").asText("the tool");
        switch (t.kind()) {
            case APPROVAL -> {
                e.put("APPROVE", "The agent calls " + tool + " with these arguments, and its turn carries on.");
                e.put("EDIT_AND_APPROVE", "The agent calls " + tool + " with your edited arguments, and its turn carries on.");
                e.put("REJECT", "The call is not made. The agent is told it was rejected, with your reason, and carries on without it.");
            }
            case PROPOSAL -> {
                e.put("PERFORMED", "You carried it out yourself. The agent is told it was done and carries on.");
                e.put("REJECT", "It is not done. The agent is told, with your reason.");
            }
            case OUTCOME_UNKNOWN -> {
                e.put("APPROVE", "You checked that the call took effect. The agent carries on as if it succeeded.");
                e.put("REJECT", "The call did not take effect. The agent is told it failed.");
            }
            case WORKFLOW_TASK -> {
                e.put("APPROVE", "The workflow carries on along its approve path.");
                e.put("REJECT", "The workflow carries on along its reject path, with your reason.");
                e.put("COMPLETE", "The workflow carries on with your answer.");
            }
        }
    }

    /** Results of the tool calls the turn made before the one waiting: the data the agent used. */
    private CompletionStage<JsonNode> dataUsed(String agentType, String sessionId, String turnId, String waitingCall) {
        return journal.events(Replay.PersistenceIds.session(agentType, sessionId)).thenCompose(evs -> {
            List<JsonNode> calls = new ArrayList<>();
            List<String> refs = new ArrayList<>();
            for (Object ev : evs) {
                JsonNode e = Json.mapper().valueToTree(ev);
                if (!turnId.equals(e.path("turnId").asText()) || !ev.getClass().getSimpleName().equals("ToolCallFinished")) continue;
                if (e.path("toolCallId").asText().equals(waitingCall)) continue;
                calls.add(e);
                if (e.hasNonNull("resultRef")) refs.add(e.path("resultRef").asText());
            }
            return runtime.services().payloads.getAll(refs).thenApply(found -> {
                ArrayNode a = Json.mapper().createArrayNode();
                for (JsonNode e : calls) {
                    ObjectNode o = a.addObject().put("tool", e.path("tool").asText());
                    JsonNode r = found.get(e.path("resultRef").asText(""));
                    if (r != null) o.set("result", r);
                    else o.put("result", "(not available)");
                }
                return (JsonNode) a;
            });
        });
    }

    /**
     * Claims a task so others see who has it. A task offered to a person is accepted (and audited); one waiting in a
     * role's inbox gets a console claim for 15 minutes, shared with every console node, which ends when it closes.
     */
    CompletionStage<JsonNode> claim(Caller c, String id) {
        Principal p = c.principal();
        return runtime.tasks().get(id).thenCompose(st -> {
            if (st == null || st.task() == null) throw new NotFound("No task " + id);
            if (st.task().assignee() != null) return outcome(gov.acceptTask(p, id));
            if (!st.open()) return CompletableFuture.completedFuture((JsonNode) Json.object().put("done", false).put("message", "The task is closed"));
            return taskTargetOf(st.task()).thenApply(target -> {
                if (!gov.may(p, ControlAction.DECIDE_TASK, target)) {
                    throw new com.provenmap.kin.governance.NotAllowedException(p.id() + " may not decide task " + id, true);
                }
                String holder = model.claimOf(id);
                if (holder != null && !holder.equals(p.id())) {
                    return (JsonNode) Json.object().put("done", false).put("message", holder + " claimed it already");
                }
                runtime.activity().publish("console", id, "Claimed", Json.object().put("by", p.id()));
                return (JsonNode) Json.object().put("done", true).put("message", "Claimed for 15 minutes");
            });
        });
    }

    private CompletionStage<Target> taskTargetOf(HumanTask t) {
        if (t.detailsRef() == null) return CompletableFuture.completedFuture(Target.task(t.taskId(), t.role(), null));
        return runtime.services().payloads.get(t.detailsRef())
                .thenApply(d -> Target.task(t.taskId(), t.role(), amountOf(d.orElse(null))));
    }

    CompletionStage<JsonNode> decide(Caller c, String id, JsonNode b) {
        Decision.Kind kind = Decision.Kind.valueOf(required(b, "decision").toUpperCase(Locale.ROOT));
        String note = text(b, "note");
        if (kind == Decision.Kind.REJECT && note == null) throw new IllegalArgumentException("A rejection needs a reason");
        JsonNode edits = b.hasNonNull("edits") ? b.path("edits") : null;
        if (kind == Decision.Kind.EDIT_AND_APPROVE && edits == null) throw new IllegalArgumentException("Edit and approve needs the edited arguments");
        return outcome(gov.decide(c.principal(), id, kind, note, edits));
    }

    /** Decides several tasks the same way, one after another; each result is reported. */
    CompletionStage<JsonNode> bulk(Caller c, JsonNode b) {
        Decision.Kind kind = Decision.Kind.valueOf(required(b, "decision").toUpperCase(Locale.ROOT));
        if (kind == Decision.Kind.EDIT_AND_APPROVE) throw new IllegalArgumentException("Edits are made one approval at a time");
        String note = text(b, "note");
        if (kind == Decision.Kind.REJECT && note == null) throw new IllegalArgumentException("A rejection needs a reason");
        List<String> ids = new ArrayList<>();
        b.path("ids").forEach(x -> ids.add(x.asText()));
        if (ids.isEmpty() || ids.size() > 100) throw new IllegalArgumentException("Pick 1 to 100 approvals");
        ArrayNode results = Json.mapper().createArrayNode();
        CompletionStage<Void> chain = CompletableFuture.completedFuture(null);
        for (String id : ids) {
            chain = chain.thenCompose(v -> gov.decide(c.principal(), id, kind, note, null)
                    .handle((o, e) -> {
                        ObjectNode r = results.addObject().put("id", id);
                        if (e != null) {
                            Throwable x = e.getCause() != null ? e.getCause() : e;
                            r.put("done", false).put("message", x.getMessage());
                        } else r.put("done", o.done()).put("message", o.message());
                        return null;
                    }));
        }
        return chain.thenApply(v -> {
            ObjectNode out = Json.object();
            out.set("results", results);
            long done = 0;
            for (JsonNode r : results) if (r.path("done").asBoolean()) done++;
            out.put("done", done).put("failed", ids.size() - done);
            return out;
        });
    }

    // ------------------------------------------------------------------------------------------- search

    /**
     * The command palette: the agents, workflows, instances, people and robots the caller may see whose id or name
     * contains the text.
     */
    CompletionStage<JsonNode> search(Caller c, String q) {
        String needle = q.trim().toLowerCase(Locale.ROOT);
        Principal p = c.principal();
        ArrayNode out = Json.mapper().createArrayNode();
        if (needle.isEmpty()) return CompletableFuture.completedFuture(out);
        for (String type : runtime.registry().types()) {
            if (type.toLowerCase(Locale.ROOT).contains(needle) && gov.may(p, ControlAction.VIEW, Target.agent(type))) {
                out.addObject().put("kind", "agent").put("id", type).put("label", type).put("link", "#/agents/" + type);
            }
        }
        Set<String> workflows = new LinkedHashSet<>();
        List<ConsoleReadModel.Instance> all = model.instances();
        all.sort(Comparator.comparing(ConsoleReadModel.Instance::lastAt, Comparator.nullsLast(Comparator.reverseOrder())));
        for (var i : all) if (i.workflowId() != null) workflows.add(i.workflowId());
        for (String w : workflows) {
            if (w.toLowerCase(Locale.ROOT).contains(needle) && gov.may(p, ControlAction.VIEW, Target.workflow(w))) {
                out.addObject().put("kind", "workflow").put("id", w).put("label", w).put("link", "#/workflows?workflow=" + w);
            }
        }
        int n = 0;
        for (var i : all) {
            if (n >= 10) break;
            boolean hit = i.id().toLowerCase(Locale.ROOT).contains(needle)
                    || (i.subjectId() != null && i.subjectId().toLowerCase(Locale.ROOT).contains(needle));
            if (hit && gov.may(p, ControlAction.VIEW, Target.instance(i.id(), i.workflowId()))) {
                out.addObject().put("kind", "instance").put("id", i.id())
                        .put("label", i.id() + " · " + i.workflowId() + " · " + i.status().toLowerCase(Locale.ROOT))
                        .put("link", "#/workflows/" + i.id());
                n++;
            }
        }
        if (!seesParticipants(p)) return CompletableFuture.completedFuture(out);
        return runtime.directory().find(null, null).thenApply(regs -> {
            for (var r : regs) {
                String id = r.id().toString();
                String name = r.id().kind() == ParticipantId.Kind.PERSON
                        ? runtime.services().people.find(r.id().id()).map(x -> x.displayName()).orElse(id) : id;
                if (id.toLowerCase(Locale.ROOT).contains(needle) || name.toLowerCase(Locale.ROOT).contains(needle)) {
                    out.addObject().put("kind", r.id().kind().name().toLowerCase(Locale.ROOT)).put("id", id)
                            .put("label", name.equals(id) ? id : name + " (" + id + ")").put("link", "#/participants/" + id);
                }
            }
            return (JsonNode) out;
        });
    }

    static Map<String, String> none() {
        return Map.of();
    }
}
