package com.provenmap.durableagents.governance.internal;

import com.provenmap.durableagents.governance.AuditEntry;
import com.provenmap.durableagents.governance.AuditLog;
import com.provenmap.durableagents.governance.AuditQuery;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** The default audit log: one {@link AuditDayEntity} per day. */
public final class JournalAuditLog implements AuditLog {

    private static final int MAX_DAYS = 92;

    private final ClusterSharding sharding;
    private final Duration timeout;

    public JournalAuditLog(ClusterSharding sharding, Duration timeout) {
        this.sharding = sharding;
        this.timeout = timeout;
    }

    static String day(Instant at) {
        return LocalDate.ofInstant(at, ZoneOffset.UTC).toString();
    }

    @Override
    public CompletionStage<Void> record(AuditEntry entry) {
        return sharding.entityRefFor(AuditDayEntity.TYPE_KEY, day(entry.at()))
                .<org.apache.pekko.Done>ask(r -> new AuditDayEntity.Record(entry, r), timeout)
                .thenApply(d -> null);
    }

    @Override
    public CompletionStage<List<AuditEntry>> search(AuditQuery q) {
        Instant to = q.to() != null ? q.to() : Instant.now();
        Instant from = q.from() != null ? q.from() : to.minus(Duration.ofDays(7));
        LocalDate first = LocalDate.ofInstant(from, ZoneOffset.UTC);
        LocalDate last = LocalDate.ofInstant(to, ZoneOffset.UTC);
        if (first.plusDays(MAX_DAYS).isBefore(last)) first = last.minusDays(MAX_DAYS);
        List<CompletableFuture<AuditDayEntity.Entries>> asks = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            String id = d.toString();
            asks.add(sharding.entityRefFor(AuditDayEntity.TYPE_KEY, id)
                    .<AuditDayEntity.Entries>ask(AuditDayEntity.Get::new, timeout).toCompletableFuture());
        }
        int limit = q.limit() <= 0 ? 200 : q.limit();
        return CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).thenApply(v -> {
            List<AuditEntry> out = new ArrayList<>();
            for (var f : asks) for (AuditEntry e : f.join().entries()) if (q.matches(e)) out.add(e);
            out.sort(Comparator.comparing(AuditEntry::at).reversed());
            return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
        });
    }
}
