package com.provenmap.durableagents.viewer;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.governance.ConsoleRole;
import com.provenmap.durableagents.governance.Governance;
import com.provenmap.durableagents.governance.PolicyChange;
import com.provenmap.durableagents.governance.Principal;
import com.provenmap.durableagents.governance.RoleGrant;

import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * The viewer's only use of the governance module, kept in its own class: the viewer does not need governance, and
 * this class is loaded only after {@link #installed} says the module is there.
 */
final class GovernanceDemo {

    private GovernanceDemo() {}

    /** Whether the governance module is on the class path and added to this runtime. */
    static boolean installed(DurableAgents runtime) {
        try {
            Class.forName("com.provenmap.durableagents.governance.Governance", false, GovernanceDemo.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
        return Check.added(runtime);
    }

    /** Whether a change was made, and why not; a viewer type, so callers need no governance class. */
    record Done(boolean done, String message) {}

    static CompletionStage<Done> setBudget(DurableAgents runtime, String agentType, Budget b, String reason) {
        Principal demo = Principal.of("dev-viewer-demo", RoleGrant.of(ConsoleRole.ADMIN));
        return Governance.of(runtime).changePolicy(demo, List.of(new PolicyChange.SetBudget(agentType, b)), -1, reason)
                .thenApply(o -> new Done(o.done(), o.message()));
    }

    private static final class Check {
        static boolean added(DurableAgents runtime) {
            return Governance.find(runtime).isPresent();
        }
    }
}
