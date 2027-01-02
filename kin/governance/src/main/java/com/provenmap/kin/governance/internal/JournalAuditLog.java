package com.provenmap.kin.governance.internal;

import com.provenmap.kin.governance.AuditEntry;
import com.provenmap.kin.governance.AuditLog;
import com.provenmap.kin.governance.AuditQuery;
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

    /** One day, page after page. */
    private CompletionStage<List<AuditEntry>> read(String day, int from, List<AuditEntry> soFar) {
        return sharding.entityRefFor(AuditDayEntity.TYPE_KEY, day)
                .<AuditDayEntity.Entries>ask(r -> new AuditDayEntity.Get(from, r), timeout)
                .thenCompose(p -> {
                    soFar.addAll(p.entries());
                    return p.next() == null ? CompletableFuture.completedFuture(soFar) : read(day, p.next(), soFar);
                });
    }

    @Override
    public CompletionStage<List<AuditEntry>> search(AuditQuery q) {
        Instant to = q.to() != null ? q.to() : Instant.now();
        Instant from = q.from() != null ? q.from() : to.minus(Duration.ofDays(7));
        LocalDate first = LocalDate.ofInstant(from, ZoneOffset.UTC);
        LocalDate last = LocalDate.ofInstant(to, ZoneOffset.UTC);
        if (first.plusDays(MAX_DAYS).isBefore(last)) first = last.minusDays(MAX_DAYS);
        List<CompletableFuture<List<AuditEntry>>> asks = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            String id = d.toString();
            asks.add(read(id, 0, new ArrayList<>()).toCompletableFuture());
        }
        int limit = q.limit() <= 0 ? AuditQuery.DEFAULT_LIMIT : q.limit();
        return CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).thenApply(v -> {
            List<AuditEntry> out = new ArrayList<>();
            for (var f : asks) for (AuditEntry e : f.join()) if (q.matches(e)) out.add(e);
            out.sort(Comparator.comparing(AuditEntry::at).reversed());
            return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
        });
    }
}
