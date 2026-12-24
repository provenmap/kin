package com.provenmap.durableagents.skill;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** The skills and profiles of a runtime, by id and version. Registered from code at startup, or published later. */
public final class SkillRegistry {

    private final Map<String, LinkedHashMap<String, Skill>> skills = new ConcurrentHashMap<>();
    private final Map<String, LinkedHashMap<String, AgentProfile>> profiles = new ConcurrentHashMap<>();

    public synchronized SkillRegistry register(Skill skill) {
        skills.computeIfAbsent(skill.id(), k -> new LinkedHashMap<>()).put(skill.version(), skill);
        return this;
    }

    public synchronized SkillRegistry register(AgentProfile profile) {
        profiles.computeIfAbsent(profile.id(), k -> new LinkedHashMap<>()).put(profile.version(), profile);
        return this;
    }

    /** The skill at {@code version}, or the latest registered when version is null. */
    public synchronized Optional<Skill> skill(String id, String version) {
        LinkedHashMap<String, Skill> v = skills.get(id);
        if (v == null || v.isEmpty()) return Optional.empty();
        if (version != null) return Optional.ofNullable(v.get(version));
        Skill last = null;
        for (Skill s : v.values()) last = s;
        return Optional.ofNullable(last);
    }

    /** A profile by {@code id} or {@code id@version}; the latest when no version is given. */
    public synchronized Optional<AgentProfile> profile(String ref) {
        int at = ref.indexOf('@');
        String id = at < 0 ? ref : ref.substring(0, at);
        String version = at < 0 ? null : ref.substring(at + 1);
        LinkedHashMap<String, AgentProfile> v = profiles.get(id);
        if (v == null || v.isEmpty()) return Optional.empty();
        if (version != null) return Optional.ofNullable(v.get(version));
        AgentProfile last = null;
        for (AgentProfile p : v.values()) last = p;
        return Optional.ofNullable(last);
    }

    public synchronized List<Skill> allSkills() {
        return skills.values().stream().flatMap(m -> m.values().stream()).toList();
    }

    public synchronized List<AgentProfile> allProfiles() {
        return profiles.values().stream().flatMap(m -> m.values().stream()).toList();
    }
}
