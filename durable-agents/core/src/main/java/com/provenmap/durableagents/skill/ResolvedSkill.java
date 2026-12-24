package com.provenmap.durableagents.skill;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A skill as an agent ends up with it.
 *
 * @param settings the defaults with every level's values applied; the console policy can still change them per turn
 * @param origin   which level added it, for example {@code profile customer-facing v2}
 */
public record ResolvedSkill(String id, String version, String description, JsonNode settings, boolean required,
                            Skill.Loading loading, String origin) {

    public String label() {
        return id + "@" + version;
    }
}
