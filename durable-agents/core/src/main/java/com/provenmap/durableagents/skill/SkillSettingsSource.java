package com.provenmap.durableagents.skill;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Settings that replace a skill's values for one agent type while the cluster runs, read at every turn. The console's
 * policy store is one; an application can supply its own.
 */
@FunctionalInterface
public interface SkillSettingsSource {

    SkillSettingsSource NONE = (agentType, skillId) -> null;

    /** Values to apply over the agent's settings for the skill, or null for none. */
    JsonNode settingsFor(String agentType, String skillId);
}
