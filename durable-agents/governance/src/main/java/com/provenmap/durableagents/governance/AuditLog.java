package com.provenmap.durableagents.governance;

import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Where control actions are recorded. The default keeps one event-sourced entity per day in the journal, so the
 * log is as durable as the rest of the runtime and needs no extra table.
 */
public interface AuditLog {

    CompletionStage<Void> record(AuditEntry entry);

    CompletionStage<List<AuditEntry>> search(AuditQuery query);
}
