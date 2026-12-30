package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.AgentReply;
import com.provenmap.durableagents.agent.AskOptions;
import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.agent.ReplyTarget;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.agent.internal.AgentControlEntity;
import com.provenmap.durableagents.agent.internal.AgentSessionEntity;
import com.provenmap.durableagents.agent.internal.BudgetEntity;
import com.provenmap.durableagents.agent.internal.SessionCommand;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.json.Json;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityRef;

import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Runs agent turns and gives operators their controls: pause, resume, roll back. */
public final class Agents {

    private final Services svc;

    Agents(Services svc) {
        this.svc = svc;
    }

    /** Asks an agent something in a session and waits for the turn to finish. */
    public CompletionStage<TurnResult> ask(String agentType, String sessionId, String text) {
        return ask(agentType, sessionId, Json.text(text), AskOptions.defaults());
    }

    /**
     * Starts a turn and returns its result. Tokens, approval requests and discard notices are passed to the
     * callbacks in {@code options}. If the turn pauses for a person, the future waits until the decision is made
     * or {@code options.timeout()} passes; the turn itself carries on either way.
     */
    public CompletionStage<TurnResult> ask(String agentType, String sessionId, JsonNode input, AskOptions options) {
        svc.requireRunning();
        CompletableFuture<TurnResult> result = new CompletableFuture<>();
        String turnId = options.turnId() != null ? options.turnId() : UUID.randomUUID().toString();
        EntityRef<SessionCommand> session = session(agentType, sessionId);
        java.time.Duration resendEvery = svc.system.settings().config().getDuration("durable-agents.ask-resend-interval");
        Behavior<AgentReply> collector = Behaviors.setup(ctx -> Behaviors.withTimers(timers -> {
            SessionCommand.StartTurn start = new SessionCommand.StartTurn(turnId, input, options.subjectId(),
                    new ReplyTarget.ToActor(ctx.getSelf()), options.overrides() == null ? Overrides.NONE : options.overrides());
            session.tell(start);
            timers.startSingleTimer("timeout", new AgentReply.DiscardPartial("__timeout__", ""), options.timeout());
            // A message to a session is delivered at most once, and can be lost while the session moves to another
            // node. The session ignores a repeat of a turn it is running and answers a finished one from its
            // record, so asking again is safe.
            if (!resendEvery.isZero()) {
                timers.startTimerWithFixedDelay("resend", new AgentReply.DiscardPartial("__resend__", ""), resendEvery);
            }
            return Behaviors.receive(AgentReply.class)
                    .onMessage(AgentReply.Token.class, t -> {
                        options.onToken().accept(t.text());
                        return Behaviors.same();
                    })
                    .onMessage(AgentReply.DiscardPartial.class, d -> {
                        if ("__timeout__".equals(d.turnId())) {
                            result.completeExceptionally(new java.util.concurrent.TimeoutException(
                                    "No result for turn " + turnId + " within " + options.timeout()));
                            return Behaviors.stopped();
                        }
                        if ("__resend__".equals(d.turnId())) {
                            try {
                                session.tell(start);
                            } catch (RuntimeException stopping) {
                                // The runtime is stopping; the timeout ends this ask.
                            }
                            return Behaviors.same();
                        }
                        options.onDiscardPartial().run();
                        return Behaviors.same();
                    })
                    .onMessage(AgentReply.ApprovalPending.class, a -> {
                        options.onApprovalPending().accept(a);
                        return Behaviors.same();
                    })
                    .onMessage(AgentReply.Finished.class, f -> {
                        result.complete(f.result());
                        return Behaviors.stopped();
                    })
                    .build();
        }));
        svc.system.systemActorOf(collector, "durable-agents-ask-" + UUID.randomUUID(), Props.empty());
        return result;
    }

    /** Starts a turn without waiting. The result goes to {@code replyTo}. */
    public void startTurn(String agentType, String sessionId, String turnId, JsonNode input, String subjectId,
                          ReplyTarget replyTo, Overrides overrides) {
        svc.startTurn(agentType, sessionId, turnId, input, subjectId, replyTo, overrides);
    }

    /**
     * Cancels a running turn. The turn ends with status CANCELLED, its open approvals close, and the agents it
     * called are cancelled too. Does nothing if the turn has already ended.
     */
    public void cancel(String agentType, String sessionId, String turnId, String by, String reason) {
        svc.cancelTurn(agentType, sessionId, turnId, by, reason);
    }

    /** The session's state: active turn, pending decisions, token and cost totals, recent turns. */
    public CompletionStage<SessionCommand.SessionView> view(String agentType, String sessionId) {
        return session(agentType, sessionId).ask(SessionCommand.GetView::new, svc.askTimeout);
    }

    /** Pauses every session of this agent type before its next model call. */
    public CompletionStage<AgentControlEntity.Status> pause(String agentType, String by) {
        return pause(agentType, by, "operator");
    }

    /** Pauses every session of this agent type before its next model call, recording why. */
    public CompletionStage<AgentControlEntity.Status> pause(String agentType, String by, String reason) {
        return control(agentType).ask(r -> new AgentControlEntity.Pause(by, reason == null ? "operator" : reason, r),
                svc.askTimeout);
    }

    public CompletionStage<AgentControlEntity.Status> resume(String agentType, String by) {
        return control(agentType).ask(r -> new AgentControlEntity.Resume(by, r), svc.askTimeout);
    }

    /** New turns of this agent type use {@code version}, which must be registered. */
    public CompletionStage<AgentControlEntity.Status> rollback(String agentType, String version, String by) {
        if (svc.agents.get(agentType, version).isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Agent " + agentType + " has no registered version " + version));
        }
        return control(agentType).ask(r -> new AgentControlEntity.SetActiveVersion(version, by, r), svc.askTimeout);
    }

    public CompletionStage<AgentControlEntity.Status> status(String agentType) {
        return control(agentType).ask(AgentControlEntity.GetStatus::new, svc.askTimeout);
    }

    public void pauseSession(String agentType, String sessionId, String by) {
        session(agentType, sessionId).tell(new SessionCommand.PauseSession(by));
    }

    public void resumeSession(String agentType, String sessionId, String by) {
        session(agentType, sessionId).tell(new SessionCommand.ResumeSession(by));
    }

    /** Tokens and spend this agent type has used on a day (UTC), counting only agents with a daily budget. */
    public CompletionStage<BudgetEntity.Usage> dailyUsage(String agentType, LocalDate day) {
        return svc.sharding().entityRefFor(BudgetEntity.TYPE_KEY, agentType + "|" + day)
                .ask(BudgetEntity.GetUsage::new, svc.askTimeout);
    }

    /** Makes the session's entity throw, to show recovery. Only when {@code durable-agents.allow-simulated-crash = on}. */
    public void simulateCrash(String agentType, String sessionId) {
        session(agentType, sessionId).tell(new SessionCommand.SimulateCrash());
    }

    EntityRef<SessionCommand> session(String agentType, String sessionId) {
        return svc.sharding().entityRefFor(AgentSessionEntity.TYPE_KEY, AgentSessionEntity.entityId(agentType, sessionId));
    }

    private EntityRef<AgentControlEntity.Command> control(String agentType) {
        return svc.sharding().entityRefFor(AgentControlEntity.TYPE_KEY, agentType);
    }
}
