package com.provenmap.durableagents.agent;

import com.provenmap.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Carried by a turn that another agent started: the chain of calling sessions and the limits passed down.
 *
 * @param chain     the session entity ids of the callers, outermost first
 * @param maxDepth  the longest chain allowed below the outermost caller
 * @param spendCap  the most this turn may spend, including the calls it makes; null for no cap
 * @param tokenCap  the most tokens this turn may use, including the calls it makes; 0 for no cap
 * @param caller    the calling session's entity id, turn id and tool call id, for the viewer
 */
public record CallContext(List<String> chain, int maxDepth, BigDecimal spendCap, long tokenCap, String caller)
        implements JsonSerializable {

    public CallContext {
        chain = chain == null ? List.of() : List.copyOf(chain);
    }

    public int depth() {
        return chain.size();
    }

    public boolean contains(String sessionEntityId) {
        return chain.contains(sessionEntityId);
    }

    /** The context for a call this turn makes. */
    public static CallContext below(CallContext parent, String callerEntityId, String caller, int grantMaxDepth,
                                    BigDecimal spendLeft, long tokensLeft) {
        List<String> chain = new ArrayList<>(parent == null ? List.of() : parent.chain());
        chain.add(callerEntityId);
        int max = parent == null ? grantMaxDepth : Math.min(parent.maxDepth(), grantMaxDepth);
        return new CallContext(chain, max, spendLeft, tokensLeft, caller);
    }
}
