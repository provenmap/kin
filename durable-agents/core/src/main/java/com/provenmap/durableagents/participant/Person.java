package com.provenmap.durableagents.participant;

import java.util.List;

/**
 * A person who can take tasks, as the application's {@link PersonDirectory} describes them. The name is shown
 * on screens and never written to the journal: events hold {@link #participantId()} only.
 */
public record Person(String id, String displayName, List<Capability> capabilities, String location) {

    public Person {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }

    public ParticipantId participantId() {
        return ParticipantId.person(id);
    }

    public Registration registration() {
        return new Registration(participantId(), capabilities, location, true);
    }
}
