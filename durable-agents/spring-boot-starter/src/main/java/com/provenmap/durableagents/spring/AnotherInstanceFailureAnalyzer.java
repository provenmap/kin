package com.provenmap.durableagents.spring;

import com.provenmap.durableagents.storage.AnotherInstanceRunningException;
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** Says what to do when the application could not start because another instance runs on the same database. */
final class AnotherInstanceFailureAnalyzer extends AbstractFailureAnalyzer<AnotherInstanceRunningException> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, AnotherInstanceRunningException cause) {
        return new FailureAnalysis(cause.getMessage(),
                "Stop the other instance, then start this one. When deploying, stop the old instance before the new "
                        + "one starts: on Kubernetes, set strategy: Recreate on the Deployment. If the other instance "
                        + "takes longer to stop than this one waits, raise durable-agents.wait-for-other-instance. "
                        + "In tests, give each application context its own database or schema, or set "
                        + "durable-agents.enabled=false where agents are not needed.",
                cause);
    }
}
