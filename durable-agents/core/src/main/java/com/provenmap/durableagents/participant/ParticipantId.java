package com.provenmap.durableagents.participant;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;
import java.util.Objects;

/**
 * Who a task goes to or who acted: {@code person:p-381}, {@code robot:R-12} or {@code agent:returns-classifier}.
 * Serialized as that string, so events stay readable. Holds an id only, never a name.
 */
public record ParticipantId(Kind kind, String id) {

    public ParticipantId {
        Objects.requireNonNull(kind, "kind");
        if (id == null || id.isBlank()) throw new IllegalArgumentException("A participant id is required");
    }

    public static ParticipantId person(String id) {
        return new ParticipantId(Kind.PERSON, id);
    }

    public static ParticipantId agent(String id) {
        return new ParticipantId(Kind.AGENT, id);
    }

    public static ParticipantId robot(String id) {
        return new ParticipantId(Kind.ROBOT, id);
    }

    /** Reads {@code kind:id}, for example {@code person:p-381}. */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ParticipantId parse(String s) {
        int i = s == null ? -1 : s.indexOf(':');
        if (i <= 0) throw new IllegalArgumentException("Not a participant id: " + s);
        return new ParticipantId(Kind.of(s.substring(0, i)), s.substring(i + 1));
    }

    @JsonValue
    @Override
    public String toString() {
        return kind.word() + ":" + id;
    }

    /** The three kinds of participant. */
    public enum Kind {
        AGENT, ROBOT, PERSON;

        public String word() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Kind of(String word) {
            return valueOf(word.trim().toUpperCase(Locale.ROOT));
        }
    }
}
