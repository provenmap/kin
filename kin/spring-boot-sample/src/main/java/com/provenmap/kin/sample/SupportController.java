package com.provenmap.kin.sample;

import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.TurnResult;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.CompletionStage;

/** Inject {@link Kin} anywhere to call an agent. */
@RestController
public class SupportController {

    private final Kin runtime;

    public SupportController(Kin runtime) {
        this.runtime = runtime;
    }

    /** One turn in the session named in the path. The session's history is kept in Postgres. */
    @PostMapping("/support/{session}")
    public CompletionStage<String> ask(@PathVariable String session, @RequestBody String question) {
        return runtime.agents().ask("support", session, question)
                .thenApply(turn -> turn.completed() ? turn.text() : turn.failureKind() + ": " + turn.message());
    }
}
