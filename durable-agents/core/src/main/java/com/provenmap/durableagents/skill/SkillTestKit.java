package com.provenmap.durableagents.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.ToolGrant;
import com.provenmap.durableagents.agent.internal.SessionEvent;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.expr.ExpressionEngine;
import com.provenmap.durableagents.expr.JsonataExpressionEngine;
import com.provenmap.durableagents.hook.AgentHook;
import com.provenmap.durableagents.hook.HookContext;
import com.provenmap.durableagents.hook.HookDecision;
import com.provenmap.durableagents.hook.HookPoint;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.replay.JournalReader;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Checks one skill on its own, without a model or an actor system: its instructions with settings filled in, what
 * each tool call would do under its approval rules and {@code BEFORE_TOOL_CALL} hooks, and how a new version would
 * have treated calls recorded in real sessions.
 *
 * <pre>{@code
 * SkillTestKit kit = SkillTestKit.of(SkillFolder.read(Path.of("skills/refund-handling")))
 *     .settings(Json.object().put("maxAmount", 100));
 * assertThat(kit.problems()).isEmpty();
 * assertThat(kit.call("issue_refund", Json.parse("{\"amount\":120}")).outcome()).isEqualTo(Outcome.ASKS);
 * kit.run(SkillTestKit.scenarios(Path.of("skills/refund-handling/tests"))).assertPassed();
 * }</pre>
 *
 * <p>The kit judges the skill alone. In a running agent the console policy (autonomy, tool switches, rules set for a
 * tool), the agent's own definition, other skills and the application's {@code ApprovalPolicy} can make a call
 * stricter; {@code Governance.preview} answers that question for a whole agent.
 */
public final class SkillTestKit {

    /** What a tool call would do. */
    public enum Outcome {
        /** Runs without asking anyone. */
        RUNS,
        /** Waits for a person in {@link CallResult#role()}. */
        ASKS,
        /** Only proposed; a person carries it out. */
        PROPOSES,
        /** A hook denied it; the model gets {@link CallResult#reason()} as the result. */
        DENIED,
        /** The skill does not grant this tool. */
        NOT_GRANTED
    }

    /**
     * @param args  the arguments the tool would get, after any hook replaced them
     * @param notes what each hook and the rule decided, in order
     */
    public record CallResult(String tool, Outcome outcome, String role, String reason, JsonNode args, List<String> notes) {}

    /** One expected outcome in a scenario. {@code role} is checked only when given. */
    public record Expectation(String tool, JsonNode args, Outcome expect, String role) {}

    /** A named set of calls with the settings and limits they run under. */
    public record Scenario(String name, JsonNode settings, JsonNode limits, List<Expectation> calls) {
        public static Scenario of(String name, Expectation... calls) {
            return new Scenario(name, null, null, List.of(calls));
        }
    }

    /** One call's check in a run. */
    public record Line(String scenario, Expectation expected, CallResult actual, boolean passed) {
        public String describe() {
            return scenario + ": " + expected.tool() + " " + expected.args() + " expected " + word(expected.expect(), expected.role())
                    + ", got " + word(actual.outcome(), actual.role()) + (actual.reason() == null ? "" : " (" + actual.reason() + ")");
        }
    }

    /** The result of {@link #run}. */
    public record Report(List<Line> lines) {
        public List<Line> failed() {
            return lines.stream().filter(l -> !l.passed()).toList();
        }

        public boolean passed() {
            return failed().isEmpty();
        }

        /** Throws an {@link AssertionError} listing every failed call. */
        public Report assertPassed() {
            if (!passed()) {
                throw new AssertionError(failed().size() + " of " + lines.size() + " calls did not do what was expected:\n  "
                        + failed().stream().map(Line::describe).collect(Collectors.joining("\n  ")));
            }
            return this;
        }
    }

    /** A tool call recorded in a real session, and whether a person was asked about it. */
    public record RecordedCall(String agentType, String sessionId, String turnId, String agentVersion, String tool,
                               JsonNode args, Instant at, boolean asked) {}

    /** How this skill would have treated recorded calls, against what happened. */
    public record Comparison(int calls, int same, List<Difference> differences) {}

    /** A recorded call this skill would treat differently: {@code asked} is what happened. */
    public record Difference(RecordedCall call, CallResult now) {}

    private static final Pattern SETTING = Pattern.compile("\\{\\{\\s*settings\\.([A-Za-z0-9_.]+)\\s*}}");

    private final Skill skill;
    private final ObjectNode settings;
    private final JsonNode limits;
    private final String agentType;
    private final ExpressionEngine expressions;

    private SkillTestKit(Skill skill, ObjectNode settings, JsonNode limits, String agentType, ExpressionEngine expressions) {
        this.skill = skill;
        this.settings = settings;
        this.limits = limits;
        this.agentType = agentType;
        this.expressions = expressions;
    }

    public static SkillTestKit of(Skill skill) {
        return new SkillTestKit(skill, skill.defaults(), Json.object(), "skill-test", new JsonataExpressionEngine());
    }

    /** Settings on top of the skill's defaults, as a policy or agent definition would set them. */
    public SkillTestKit settings(JsonNode overrides) {
        ObjectNode s = skill.defaults();
        if (overrides != null && overrides.isObject()) s.setAll((ObjectNode) overrides.deepCopy());
        return new SkillTestKit(skill, s, limits, agentType, expressions);
    }

    /** The policy limits a condition reads as {@code limits.<name>}. */
    public SkillTestKit limits(JsonNode limits) {
        return new SkillTestKit(skill, settings, limits == null ? Json.object() : limits, agentType, expressions);
    }

    /** The agent type hooks see in their context. */
    public SkillTestKit agentType(String type) {
        return new SkillTestKit(skill, settings, limits, type, expressions);
    }

    public SkillTestKit expressions(ExpressionEngine engine) {
        return new SkillTestKit(skill, settings, limits, agentType, engine);
    }

    public Skill skill() {
        return skill;
    }

    /** The settings in use: the defaults with any overrides. */
    public JsonNode currentSettings() {
        return settings.deepCopy();
    }

    /** The instructions as the model would see them, with settings filled in. */
    public String prompt() {
        return skill.instructions().stream().map(s -> (s.title() == null ? "" : "## " + s.title() + "\n")
                + Json.renderSettings(s.text(), settings)).collect(Collectors.joining("\n\n"));
    }

    /** A resource's text, or null when the skill has none by that name. */
    public String resource(String name) {
        return skill.resources().get(name);
    }

    /**
     * What is wrong with the skill that can be found without running it: conditions that do not parse, settings the
     * instructions or conditions name but the skill does not have, defaults that do not match the settings' types, a
     * rule that asks without a role, and an on-demand skill with no description.
     */
    public List<String> problems() {
        List<String> out = new ArrayList<>();
        Set<String> known = new HashSet<>();
        settings.fieldNames().forEachRemaining(known::add);
        if (skill.settingsSchema() != null) skill.settingsSchema().path("properties").fieldNames().forEachRemaining(known::add);
        for (InstructionSection s : skill.instructions()) {
            Matcher m = SETTING.matcher(s.text() == null ? "" : s.text());
            while (m.find()) {
                String top = m.group(1).split("\\.")[0];
                if (!known.contains(top)) out.add("instructions name settings." + m.group(1) + ", which the skill does not have");
            }
        }
        for (ToolGrant g : skill.tools()) {
            ApprovalRule r = g.approval();
            if (r == null) continue;
            if (r.condition() != null) {
                try {
                    expressions.check(r.condition());
                } catch (RuntimeException e) {
                    out.add("tool " + g.tool() + ": the condition does not parse: " + e.getMessage());
                }
                Matcher m = Pattern.compile("settings\\.([A-Za-z0-9_]+)").matcher(r.condition());
                while (m.find()) {
                    if (!known.contains(m.group(1))) out.add("tool " + g.tool() + ": the condition reads settings." + m.group(1)
                            + ", which the skill does not have");
                }
            }
            if (r.mode() != com.provenmap.durableagents.approval.ApprovalMode.NEVER_ASK && r.role() == null) {
                out.add("tool " + g.tool() + " asks for approval but names no role");
            }
        }
        if (skill.settingsSchema() != null) {
            skill.settingsSchema().path("properties").fields().forEachRemaining(e -> {
                JsonNode p = e.getValue();
                if (!p.has("default")) return;
                String type = p.path("type").asText("");
                JsonNode d = p.get("default");
                boolean ok = switch (type) {
                    case "number" -> d.isNumber();
                    case "integer" -> d.isIntegralNumber();
                    case "string" -> d.isTextual();
                    case "boolean" -> d.isBoolean();
                    case "array" -> d.isArray();
                    case "object" -> d.isObject();
                    default -> true;
                };
                if (!ok) out.add("setting " + e.getKey() + " is a " + type + " but its default is " + d);
            });
        }
        if (skill.loading() == Skill.Loading.ON_DEMAND && (skill.description() == null || skill.description().isBlank())) {
            out.add("the skill loads on demand but has no description, so the model cannot tell when to load it");
        }
        return out;
    }

    /** What a call of {@code tool} with {@code args} would do under this skill. */
    public CallResult call(String tool, JsonNode args) {
        ToolGrant grant = skill.tools().stream().filter(g -> g.tool().equals(tool)).findFirst().orElse(null);
        if (grant == null) return new CallResult(tool, Outcome.NOT_GRANTED, null, "the skill does not grant " + tool, args, List.of());
        List<String> notes = new ArrayList<>();
        JsonNode current = args == null ? Json.object() : args;
        HookContext ctx = new HookContext(agentType, "skill-test", "skill-test-turn", skill.version(), null, settings, expressions);
        for (AgentHook h : skill.hooks()) {
            if (!h.points().contains(HookPoint.BEFORE_TOOL_CALL)) continue;
            HookDecision d;
            try {
                d = h.beforeToolCall(ctx, tool, current).toCompletableFuture()
                        .get(h.timeout().toMillis(), TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                boolean closed = h.failsClosed(HookPoint.BEFORE_TOOL_CALL);
                notes.add("hook " + h.id() + " failed " + (closed ? "closed" : "open") + ": " + e);
                if (closed) return new CallResult(tool, Outcome.DENIED, null, "hook " + h.id() + " failed", current, notes);
                continue;
            }
            if (d == null || d.proceeds()) {
                notes.add("hook " + h.id() + ": proceed");
                continue;
            }
            notes.add("hook " + h.id() + ": " + d.kind().name().toLowerCase(Locale.ROOT) + (d.text() == null ? "" : " (" + d.text() + ")"));
            switch (d.kind()) {
                case DENY -> {
                    return new CallResult(tool, Outcome.DENIED, null, d.text(), current, notes);
                }
                case ASK -> {
                    return new CallResult(tool, Outcome.ASKS, d.role(), d.text(), current, notes);
                }
                case REPLACE -> current = d.value() == null ? current : d.value();
                default -> notes.add("hook " + h.id() + ": " + d.kind() + " means nothing before a tool call; ignored");
            }
        }
        ApprovalRule rule = grant.approval() == null ? ApprovalRule.never() : grant.approval();
        return switch (rule.mode()) {
            case NEVER_ASK -> done(tool, Outcome.RUNS, null, null, current, notes, "rule: runs");
            case ALWAYS_ASK -> done(tool, Outcome.ASKS, rule.role(), "the rule always asks", current, notes, "rule: always asks");
            case PROPOSE_ONLY -> done(tool, Outcome.PROPOSES, rule.role(), "the rule only proposes", current, notes, "rule: proposes");
            case ASK_ABOVE_LIMIT -> {
                if (rule.condition() == null) yield done(tool, Outcome.ASKS, rule.role(), "no condition", current, notes, "rule: asks");
                ObjectNode doc = Json.object();
                doc.set("args", current);
                doc.set("limits", limits);
                doc.set("settings", settings);
                boolean asks;
                String why;
                try {
                    asks = expressions.evaluateBoolean(rule.condition(), doc);
                    why = rule.condition() + " is " + asks;
                } catch (RuntimeException e) {
                    asks = true;
                    why = "the condition failed, so it asks: " + e.getMessage();
                }
                yield done(tool, asks ? Outcome.ASKS : Outcome.RUNS, asks ? rule.role() : null, why, current, notes, "rule: " + why);
            }
        };
    }

    private static CallResult done(String tool, Outcome o, String role, String reason, JsonNode args, List<String> notes, String note) {
        List<String> n = new ArrayList<>(notes);
        n.add(note);
        return new CallResult(tool, o, role, reason, args, List.copyOf(n));
    }

    /** Runs each scenario's calls under its settings and limits, and compares them with what was expected. */
    public Report run(List<Scenario> scenarios) {
        List<Line> lines = new ArrayList<>();
        for (Scenario s : scenarios) {
            SkillTestKit k = this;
            if (s.settings() != null) k = k.settings(s.settings());
            if (s.limits() != null) k = k.limits(s.limits());
            for (Expectation e : s.calls()) {
                CallResult r = k.call(e.tool(), e.args());
                boolean ok = r.outcome() == e.expect() && (e.role() == null || e.role().equals(r.role()));
                lines.add(new Line(s.name(), e, r, ok));
            }
        }
        return new Report(lines);
    }

    /**
     * Reads scenarios from a JSON file, or from every {@code .json} file in a folder (a skill folder's
     * {@code tests/}). A file holds one scenario or a list of them:
     * <pre>{@code
     * {"name": "large refunds", "settings": {"maxAmount": 100},
     *  "calls": [{"tool": "issue_refund", "args": {"amount": 120}, "expect": "asks", "role": "finance"}]}
     * }</pre>
     */
    public static List<Scenario> scenarios(Path fileOrFolder) {
        List<Path> files;
        if (Files.isDirectory(fileOrFolder)) {
            try (Stream<Path> s = Files.list(fileOrFolder)) {
                files = s.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } else {
            files = List.of(fileOrFolder);
        }
        List<Scenario> out = new ArrayList<>();
        for (Path f : files) {
            JsonNode n;
            try {
                n = Json.parse(Files.readString(f));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            List<JsonNode> items = new ArrayList<>();
            if (n.isArray()) n.forEach(items::add);
            else items.add(n);
            int i = 0;
            for (JsonNode s : items) {
                i++;
                String name = s.path("name").asText(f.getFileName() + (items.size() > 1 ? " #" + i : ""));
                List<Expectation> calls = new ArrayList<>();
                for (JsonNode c : s.path("calls")) {
                    String expect = c.path("expect").asText("");
                    Outcome o;
                    try {
                        o = Outcome.valueOf(expect.toUpperCase(Locale.ROOT).replace('-', '_'));
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException(f + ": scenario " + name + ": expect must be one of runs, asks, proposes, "
                                + "denied or not_granted, not " + expect);
                    }
                    calls.add(new Expectation(c.path("tool").asText(), c.has("args") ? c.get("args") : Json.object(), o,
                            c.hasNonNull("role") ? c.get("role").asText() : null));
                }
                out.add(new Scenario(name, s.get("settings"), s.get("limits"), calls));
            }
        }
        return out;
    }

    /**
     * Tool calls an agent type made in recorded sessions since {@code since}, with their arguments, for the tools
     * this skill grants. Sessions are found from the journal; when the journal cannot list ids (the in-memory test
     * journal), pass them in {@code sessionIds}. Calls whose arguments were erased come back with null arguments.
     */
    public CompletionStage<List<RecordedCall>> recorded(DurableAgents runtime, String agentType, Instant since,
                                                         Collection<String> sessionIds, int maxSessions) {
        JournalReader journal = new JournalReader(runtime.system());
        String prefix = "durable-agents-session|";
        Set<String> tools = skill.tools().stream().map(ToolGrant::tool).collect(Collectors.toSet());
        return journal.persistenceIds(Math.max(maxSessions, 1) * 8).thenCompose(ids -> {
            LinkedHashSet<String> wanted = new LinkedHashSet<>();
            for (String pid : ids) {
                if (pid.startsWith(prefix + agentType + "|")) wanted.add(pid.substring((prefix + agentType + "|").length()));
            }
            if (sessionIds != null) wanted.addAll(sessionIds);
            List<String> read = wanted.stream().limit(maxSessions).toList();
            List<CompletableFuture<List<Object[]>>> fs = new ArrayList<>();
            for (String id : read) {
                fs.add(journal.events(prefix + agentType + "|" + id).toCompletableFuture()
                        .thenApply(evs -> calls(id, evs, since, tools)).exceptionally(x -> List.of()));
            }
            return CompletableFuture.allOf(fs.toArray(CompletableFuture[]::new)).thenCompose(v -> {
                List<Object[]> raw = new ArrayList<>();
                fs.forEach(f -> raw.addAll(f.join()));
                List<String> refs = raw.stream().map(r -> (String) r[4]).filter(r -> r != null).distinct().toList();
                return runtime.services().payloads.getAll(refs).thenApply(args -> raw.stream().map(r -> new RecordedCall(agentType,
                        (String) r[0], (String) r[1], (String) r[2], (String) r[3], r[4] == null ? null : args.get((String) r[4]),
                        (Instant) r[5], (Boolean) r[6])).toList());
            });
        });
    }

    private static List<Object[]> calls(String session, List<Object> events, Instant since, Set<String> tools) {
        Map<String, String> versions = new HashMap<>();
        Set<String> asked = new HashSet<>();
        List<SessionEvent.ModelCallFinished> finished = new ArrayList<>();
        for (Object o : events) {
            if (o instanceof SessionEvent.TurnStarted ts) versions.put(ts.turnId(), ts.agentVersion());
            if (o instanceof SessionEvent.ApprovalRequested ar) asked.add(ar.turnId() + "/" + ar.toolCallId());
            if (o instanceof SessionEvent.ModelCallFinished mf && (since == null || !mf.at().isBefore(since))) finished.add(mf);
        }
        List<Object[]> out = new ArrayList<>();
        for (SessionEvent.ModelCallFinished mf : finished) {
            for (SessionEvent.ToolCallRef tc : mf.toolCalls()) {
                if (!tools.contains(tc.tool())) continue;
                out.add(new Object[]{session, mf.turnId(), versions.get(mf.turnId()), tc.tool(), tc.argsRef(), mf.at(),
                        asked.contains(mf.turnId() + "/" + tc.toolCallId())});
            }
        }
        return out;
    }

    /**
     * How this skill, with its settings, would have treated recorded calls: a call differs when it would now ask (or
     * be denied or proposed) and no one was asked then, or the other way round. What was asked then also reflects
     * the policy and the rest of the agent, so a difference is a call to look at, not proof the skill changed it.
     * Calls whose arguments were erased are left out.
     */
    public Comparison compare(List<RecordedCall> calls) {
        int n = 0, same = 0;
        List<Difference> diffs = new ArrayList<>();
        for (RecordedCall c : calls) {
            if (c.args() == null) continue;
            n++;
            CallResult r = call(c.tool(), c.args());
            boolean asksNow = r.outcome() != Outcome.RUNS;
            if (asksNow == c.asked()) same++;
            else diffs.add(new Difference(c, r));
        }
        return new Comparison(n, same, diffs);
    }

    private static String word(Outcome o, String role) {
        String w = o.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return role == null ? w : w + " " + role;
    }
}
