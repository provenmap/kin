package com.provenmap.kin.governance;

import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Where control actions are recorded. The default keeps one event-sourced entity per day in the journal, so the
 * log is as durable as the rest of the runtime and needs no extra table.
 */
public interface AuditLog {

    /**
     * Writes an entry. {@link Governance} writes each action twice under one id: as {@link AuditEntry#STARTED} before it
     * runs, and with its outcome after, which should replace the first. It does not run an action whose first entry
     * could not be written, unless the action pauses or cancels something ({@link ControlAction#stops()}). A failed call
     * is tried again, so the same entry can arrive more than once, and a slow first entry can arrive after the second.
     */
    CompletionStage<Void> record(AuditEntry entry);

    CompletionStage<List<AuditEntry>> search(AuditQuery query);
}
