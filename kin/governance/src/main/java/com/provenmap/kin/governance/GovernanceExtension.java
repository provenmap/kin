package com.provenmap.kin.governance;

import com.provenmap.kin.Kin;
import com.provenmap.kin.extension.ExtensionContext;
import com.provenmap.kin.extension.RuntimeExtension;
import com.provenmap.kin.extension.RuntimeOverrides;
import com.provenmap.kin.governance.internal.AuditDayEntity;
import com.provenmap.kin.governance.internal.JournalAuditLog;
import com.provenmap.kin.governance.internal.PolicyApprovals;
import com.provenmap.kin.governance.internal.PolicyCache;
import com.provenmap.kin.governance.internal.PolicyEntity;
import com.provenmap.kin.governance.internal.PolicyOverrides;
import org.apache.pekko.cluster.sharding.typed.javadsl.Entity;

import java.util.concurrent.CompletableFuture;

/**
 * Adds governance to a runtime: the live policy (autonomy, rules, limits, budgets, switches, rollouts, hooks and
 * pauses, changed while running and shared by every node), roles and scopes for every control, and the audit log.
 * Create it with {@link Governance#extension()} and reach the controls with {@link Governance#of}.
 */
public final class GovernanceExtension implements RuntimeExtension {

    private final AuditLog requestedAudit;
    private volatile PolicyCache cache;
    private volatile AuditLog audit;
    private volatile Governance governance;
    private final CompletableFuture<Void> policyLoaded = new CompletableFuture<>();
    private final PolicyOverrides overrides = new PolicyOverrides(() -> cache == null ? Policy.empty() : cache.current(),
            policyLoaded);

    GovernanceExtension(AuditLog auditLog) {
        this.requestedAudit = auditLog;
    }

    @Override
    public RuntimeOverrides overrides() {
        return overrides;
    }

    @Override
    public void start(ExtensionContext ctx) {
        PolicyCache c = new PolicyCache(ctx.system(), policyLoaded);
        c.reportTo(ctx.activity());
        cache = c;
        // Remembered, so it is never passivated and a scheduled change's timer keeps running.
        ctx.init(Entity.of(PolicyEntity.TYPE_KEY, ec -> PolicyEntity.create(c::publish, ctx.activity()))
                .withSettings(ctx.remembered()));
        ctx.init(Entity.of(AuditDayEntity.TYPE_KEY, ec -> AuditDayEntity.create(ec.getEntityId())));
        c.load(ctx.system(), ctx.askTimeout());
        c.refresh(ctx.system(), ctx.askTimeout(), ctx.system().settings().config().getDuration("kin.policy-refresh-interval"));
        audit = requestedAudit != null ? requestedAudit : new JournalAuditLog(ctx.sharding(), ctx.askTimeout());
    }

    @Override
    public void started(Kin runtime) {
        governance = new Governance(runtime, this, audit);
    }

    /** The controls; available once the runtime has started. */
    public Governance governance() {
        Governance g = governance;
        if (g == null) throw new IllegalStateException("The runtime has not started yet");
        return g;
    }

    PolicyCache cache() {
        return cache;
    }

    PolicyApprovals approvals() {
        return overrides.approvals();
    }
}
