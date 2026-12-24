package com.provenmap.durableagents.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.ToolGrant;
import com.provenmap.durableagents.agent.internal.AgentSessionEntity;
import com.provenmap.durableagents.agent.internal.SessionEvent;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.governance.internal.PolicyApprovals;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.replay.JournalReader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * What a policy change would have done to the tool calls agents made recently: each past call that changes something
 * is put through the approval rules twice, under the policy in force and under the changed one. Read-only tools and
 * calls to other agents are left out, as autonomy does not apply to them. Hooks that ask for approval are not
 * replayed. A call whose arguments were erased counts as asking, as it would at run time.
 *
 * @param sessionsRead how many sessions' journals were read
 * @param complete     false when there were more sessions than the limit
 * @param agents       one entry per agent type the change touches
 */
public record PolicyPreview(Instant since, int sessionsRead, boolean complete, List<AgentPreview> agents)
        implements JsonSerializable {

    /**
     * @param calls         past calls that change something
     * @param askedNow      how many of them the policy in force asks about
     * @param askedAfter    how many the changed policy would ask about
     * @param offAfter      how many the changed policy would refuse, because the tool is switched off
     * @param askedActually how many were really asked about when they were made
     * @param byAutonomy    how many each autonomy level would ask about, with the rest of the changed policy as is
     * @param examples      up to five calls whose outcome changes
     */
    public record AgentPreview(String agentType, int calls, int askedNow, int askedAfter, int offAfter,
                               int askedActually, Map<Autonomy, Integer> byAutonomy, List<Example> examples)
            implements JsonSerializable {}

    /** One past call. {@code before} and {@code after} are runs, asks, proposes or off. */
    public record Example(String sessionId, String turnId, String tool, JsonNode args, Instant at, String before,
                          String after) implements JsonSerializable {}

    private record Call(String agentType, String sessionId, String turnId, String agentVersion, String tool,
                        String argsRef, Instant at, boolean asked) {}

    static final String SESSION_PREFIX = AgentSessionEntity.TYPE_KEY.name() + "|";

    static CompletionStage<PolicyPreview> of(Services svc, PolicyApprovals pa, JournalReader journal, Policy now, Policy after,
                                             Set<String> agentTypes, Instant since, Collection<String> knownSessions,
                                             int maxSessions) {
        return journal.persistenceIds(maxSessions * 8).thenCompose(ids -> {
            LinkedHashSet<String> wanted = new LinkedHashSet<>();
            for (String pid : ids) {
                if (pid.startsWith(SESSION_PREFIX)) wanted.add(pid.substring(SESSION_PREFIX.length()));
            }
            if (knownSessions != null) wanted.addAll(knownSessions);
            List<String> entities = wanted.stream().filter(e -> agentTypes.contains(typeOf(e))).toList();
            boolean complete = entities.size() <= maxSessions;
            List<String> read = entities.subList(0, Math.min(entities.size(), maxSessions));
            List<CompletableFuture<List<Call>>> fs = new ArrayList<>();
            for (String e : read) {
                fs.add(journal.events(SESSION_PREFIX + e).toCompletableFuture()
                        .thenApply(evs -> calls(e, evs, since)).exceptionally(x -> List.of()));
            }
            return CompletableFuture.allOf(fs.toArray(CompletableFuture[]::new)).thenCompose(v -> {
                List<Call> calls = new ArrayList<>();
                fs.forEach(f -> calls.addAll(f.join()));
                List<String> refs = calls.stream().map(Call::argsRef).filter(r -> r != null).distinct().toList();
                return svc.payloads.getAll(refs).thenApply(args -> new PolicyPreview(since, read.size(), complete,
                        agentTypes.stream().sorted().map(t -> agent(svc, pa, now, after, t, calls, args)).toList()));
            });
        });
    }

    private static String typeOf(String entityId) {
        int bar = entityId.indexOf('|');
        return bar < 0 ? entityId : entityId.substring(0, bar);
    }

    private static List<Call> calls(String entityId, List<Object> events, Instant since) {
        String type = typeOf(entityId);
        String session = entityId.substring(Math.min(entityId.length(), type.length() + 1));
        Map<String, String> versions = new HashMap<>();
        Set<String> asked = new java.util.HashSet<>();
        List<Call> out = new ArrayList<>();
        List<SessionEvent.ModelCallFinished> finished = new ArrayList<>();
        for (Object o : events) {
            if (o instanceof SessionEvent.TurnStarted ts) versions.put(ts.turnId(), ts.agentVersion());
            if (o instanceof SessionEvent.ApprovalRequested ar) asked.add(ar.turnId() + "/" + ar.toolCallId());
            if (o instanceof SessionEvent.ModelCallFinished mf && !mf.at().isBefore(since)) finished.add(mf);
        }
        for (SessionEvent.ModelCallFinished mf : finished) {
            for (SessionEvent.ToolCallRef tc : mf.toolCalls()) {
                out.add(new Call(type, session, mf.turnId(), versions.get(mf.turnId()), tc.tool(), tc.argsRef(), mf.at(),
                        asked.contains(mf.turnId() + "/" + tc.toolCallId())));
            }
        }
        return out;
    }

    private static AgentPreview agent(Services svc, PolicyApprovals pa, Policy now, Policy after, String type, List<Call> all,
                                      Map<String, JsonNode> args) {
        int calls = 0, askedNow = 0, askedAfter = 0, offAfter = 0, actually = 0;
        EnumMap<Autonomy, Integer> byLevel = new EnumMap<>(Autonomy.class);
        for (Autonomy a : Autonomy.values()) byLevel.put(a, 0);
        List<Example> examples = new ArrayList<>();
        for (Call c : all) {
            if (!c.agentType().equals(type)) continue;
            AgentDefinition def = (c.agentVersion() == null ? Optional.<AgentDefinition>empty()
                    : svc.agents.get(type, c.agentVersion())).or(() -> svc.agents.latest(type)).orElse(null);
            if (def == null) continue;
            var tool = svc.tools.get(c.tool()).orElse(null);
            ToolGrant grant = grantOf(svc, def, c.tool());
            if (tool == null || grant == null || tool.descriptor().readOnly()) continue;
            JsonNode a = args.get(c.argsRef());
            calls++;
            if (c.asked()) actually++;
            String before = outcome(svc, pa, now, def, grant, a);
            String later = outcome(svc, pa, after, def, grant, a);
            if (!before.equals("runs")) askedNow++;
            if (later.equals("off")) offAfter++;
            else if (!later.equals("runs")) askedAfter++;
            for (Autonomy level : Autonomy.values()) {
                Policy p = new PolicyChange.SetAutonomy(type, level).apply(after);
                String o = outcome(svc, pa, p, def, grant, a);
                if (!o.equals("runs") && !o.equals("off")) byLevel.merge(level, 1, Integer::sum);
            }
            if (!before.equals(later) && examples.size() < 5) {
                examples.add(new Example(c.sessionId(), c.turnId(), c.tool(), a, c.at(), before, later));
            }
        }
        return new AgentPreview(type, calls, askedNow, askedAfter, offAfter, actually, byLevel, examples);
    }

    private static ToolGrant grantOf(Services svc, AgentDefinition def, String tool) {
        ToolGrant g = def.grant(tool).orElse(null);
        if (g != null) return g;
        for (var rs : def.resolvedSkills()) {
            var sk = svc.skills.skill(rs.id(), rs.version()).orElse(null);
            if (sk == null) continue;
            for (ToolGrant sg : sk.tools()) if (sg.tool().equals(tool)) return sg;
        }
        return null;
    }

    private static String outcome(Services svc, PolicyApprovals pa, Policy p, AgentDefinition def, ToolGrant grant, JsonNode args) {
        if (p.switchOf(def.type(), grant.tool()) == ToolSwitch.OFF) return "off";
        ApprovalRule declared = grant.approval() == null ? ApprovalRule.never() : grant.approval();
        ApprovalRule rule = pa.ruleFor(p, def.type(), grant.tool(), declared);
        return switch (rule.mode()) {
            case NEVER_ASK -> "runs";
            case ALWAYS_ASK -> "asks";
            case PROPOSE_ONLY -> "proposes";
            case ASK_ABOVE_LIMIT -> {
                if (rule.condition() == null || args == null) yield "asks";
                ObjectNode doc = com.provenmap.durableagents.json.Json.object();
                doc.set("args", args);
                doc.set("limits", pa.limits(p, def.type()));
                doc.set("settings", svc.skillSettings(def, com.provenmap.durableagents.governance.internal.PolicyOverrides.view(p)));
                try {
                    yield svc.expressions.evaluateBoolean(rule.condition(), doc) ? "asks" : "runs";
                } catch (RuntimeException e) {
                    yield "asks";
                }
            }
        };
    }
}
