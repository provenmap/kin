package com.provenmap.durableagents.workflow;

import com.provenmap.durableagents.agent.Overrides;

import java.util.HashMap;
import java.util.Map;

/**
 * Options for starting a workflow instance.
 *
 * @param version        a published spec version, or null for the newest
 * @param subjectId      the customer or other data subject; payloads are erased by it
 * @param agentOverrides per agent type: model, prompt or agent version to use instead of the published one (eval hook)
 * @param startedBy      who started it, recorded in the start event: for example {@code trigger:parcel-received}
 */
public record StartOptions(Integer version, String subjectId, Map<String, Overrides> agentOverrides, String startedBy) {

    public StartOptions(Integer version, String subjectId, Map<String, Overrides> agentOverrides) {
        this(version, subjectId, agentOverrides, null);
    }

    public static StartOptions defaults() {
        return new StartOptions(null, null, Map.of(), null);
    }

    public StartOptions subject(String id) {
        return new StartOptions(version, id, agentOverrides, startedBy);
    }

    public StartOptions version(int v) {
        return new StartOptions(v, subjectId, agentOverrides, startedBy);
    }

    public StartOptions startedBy(String who) {
        return new StartOptions(version, subjectId, agentOverrides, who);
    }

    public StartOptions override(String agentType, Overrides o) {
        Map<String, Overrides> m = new HashMap<>(agentOverrides);
        m.put(agentType, o);
        return new StartOptions(version, subjectId, Map.copyOf(m), startedBy);
    }
}
