package com.provenmap.durableagents.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Json;

/**
 * A skill as an agent or profile uses it.
 *
 * @param version  an exact version, or null for the latest registered
 * @param settings values that replace the skill's defaults
 * @param required more specific levels can't remove the skill (a governance rule)
 * @param removed  removes a skill a more general level added
 */
public record SkillRef(String id, String version, JsonNode settings, boolean required, boolean removed) {

    public static SkillRef of(String id) {
        return new SkillRef(id, null, null, false, false);
    }

    public static SkillRef remove(String id) {
        return new SkillRef(id, null, null, false, true);
    }

    public SkillRef version(String v) {
        return new SkillRef(id, v, settings, required, removed);
    }

    /** More specific levels can't remove the skill. */
    public SkillRef asRequired() {
        return new SkillRef(id, version, settings, true, removed);
    }

    public SkillRef setting(String name, Object value) {
        ObjectNode s = settings == null ? Json.object() : ((ObjectNode) settings).deepCopy();
        s.set(name, Json.toJson(value));
        return new SkillRef(id, version, s, required, removed);
    }

    public SkillRef settings(JsonNode s) {
        return new SkillRef(id, version, s, required, removed);
    }
}
