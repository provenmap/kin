package com.provenmap.durableagents.governance;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.extension.ExtensionContext;
import com.provenmap.durableagents.extension.RuntimeExtension;
import com.provenmap.durableagents.extension.RuntimeOverrides;
import com.provenmap.durableagents.governance.internal.AuditDayEntity;
import com.provenmap.durableagents.governance.internal.JournalAuditLog;
import com.provenmap.durableagents.governance.internal.PolicyApprovals;
import com.provenmap.durableagents.governance.internal.PolicyCache;
import com.provenmap.durableagents.governance.internal.PolicyEntity;
import com.provenmap.durableagents.governance.internal.PolicyOverrides;
import org.apache.pekko.cluster.sharding.typed.javadsl.Entity;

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
    private final PolicyOverrides overrides = new PolicyOverrides(() -> cache == null ? Policy.empty() : cache.current());

    GovernanceExtension(AuditLog auditLog) {
        this.requestedAudit = auditLog;
    }

    @Override
    public RuntimeOverrides overrides() {
        return overrides;
    }

    @Override
    public void start(ExtensionContext ctx) {
        PolicyCache c = new PolicyCache(ctx.system());
        c.reportTo(ctx.activity());
        cache = c;
        // Remembered, so it is never passivated and a scheduled change's timer keeps running.
        ctx.init(Entity.of(PolicyEntity.TYPE_KEY, ec -> PolicyEntity.create(c::publish, ctx.activity()))
                .withSettings(ctx.remembered()));
        ctx.init(Entity.of(AuditDayEntity.TYPE_KEY, ec -> AuditDayEntity.create(ec.getEntityId())));
        c.load(ctx.system(), ctx.askTimeout());
        audit = requestedAudit != null ? requestedAudit : new JournalAuditLog(ctx.sharding(), ctx.askTimeout());
    }

    @Override
    public void started(DurableAgents runtime) {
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
