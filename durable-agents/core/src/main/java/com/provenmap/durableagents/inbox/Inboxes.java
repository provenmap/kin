package com.provenmap.durableagents.inbox;

import com.provenmap.durableagents.participant.ParticipantId;

/** Inbox entity ids: one inbox per role ({@code role|finance}) and one per participant ({@code person|p-381}). */
public final class Inboxes {

    private Inboxes() {}

    public static String role(String role) {
        return "role|" + (role == null ? "" : role);
    }

    public static String of(ParticipantId who) {
        return who.kind().word() + "|" + who.id();
    }
}
