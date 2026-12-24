package com.provenmap.durableagents.agent;

import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Lets an agent call another agent the way it calls a tool. Granted with {@link AgentDefinition.Builder#agent}.
 *
 * <pre>{@code
 * .agent(AgentCall.to("pricing").timeout(Duration.ofMinutes(1)).maxSpend("0.20"))
 * .agent(AgentCall.to("returns-agent").mode(AgentCall.Mode.HANDOFF))
 * .agent(AgentCall.withCapability("approve-refund").as("ask_approver"))
 * }</pre>
 *
 * <p>Each call is a turn of the other agent in its own session, with its own history, budget and approvals.
 * The call is recorded on both sides and survives a node failure on either side.
 *
 * @param agentType   the agent to call, or null when {@code capability} chooses it
 * @param capability  call any agent with this capability; the model picks one, unless {@code pick} is set
 * @param pick        how the runtime picks among agents with the capability; {@link Pick#MODEL} lets the model pick
 * @param toolName    the name the model sees; defaults to {@code ask_<agent>} or {@code ask_<capability>}
 * @param description what the model is told the tool does; defaults to the called agent's purpose
 * @param mode        wait for the answer, start without waiting, or hand the conversation over
 * @param session     which session of the called agent takes the call
 * @param sessionExpr for {@link SessionMode#NAMED}: a JSONata expression over {@code args}, {@code subjectId}
 *                    and {@code caller} that gives the session id
 * @param context     how much of the caller's conversation the called agent receives
 * @param contextItems for {@link Context#LAST}: how many recent messages
 * @param timeout     the longest the caller waits; the called turn is cancelled after it. Null means 5 minutes
 * @param maxSpend    the most the call may spend, including the calls it makes in turn; null for no cap
 * @param maxTokens   the most tokens the call may use, including the calls it makes; 0 for no cap
 * @param maxDepth    the longest chain of calls this call may start; 0 means the runtime default (3)
 * @param maxConcurrent how many of these calls one turn may have open at once; 0 means the default (4)
 * @param approval    whether a person must approve the call first; null means never
 * @param overrides   model, prompt or agent version for the called turn
 * @param wake        for {@link Mode#START}: start a turn of the caller when the answer arrives and it is idle
 * @param failTurn    fail the caller's turn when the call fails, instead of telling the model
 */
public record AgentCall(String agentType, String capability, Pick pick, String toolName, String description,
                        Mode mode, SessionMode session, String sessionExpr, Context context, int contextItems,
                        Duration timeout, BigDecimal maxSpend, long maxTokens, int maxDepth, int maxConcurrent,
                        ApprovalRule approval, Overrides overrides, boolean wake, boolean failTurn)
        implements JsonSerializable {

    public static final int DEFAULT_MAX_DEPTH = 3;
    public static final int DEFAULT_MAX_CONCURRENT = 4;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

    public enum Mode {
        /** The caller's turn waits; the other agent's answer is the tool result. */
        CALL,
        /** The tool returns at once; the answer arrives later in the caller's session. */
        START,
        /** The caller's turn ends; the other agent answers whoever was waiting for the caller. */
        HANDOFF
    }

    public enum SessionMode {
        /** A new session for every call. */
        FRESH,
        /** One session per calling session, so the called agent remembers earlier calls from it. */
        PER_CALLER,
        /** A session id given by {@code sessionExpr}, which several callers can share. */
        NAMED
    }

    public enum Context {
        /** Only the arguments. */
        NONE,
        /** The arguments and the caller's last {@code contextItems} messages. */
        LAST,
        /** The arguments and the caller's whole conversation. */
        TRANSCRIPT
    }

    public enum Pick {
        /** The model names the agent in an {@code agent} argument. */
        MODEL,
        /** The runtime picks the agent with the fewest open tasks. */
        LEAST_BUSY,
        /** The runtime picks the first agent with the capability, by type name. */
        FIRST
    }

    public static AgentCall to(String agentType) {
        return new AgentCall(agentType, null, Pick.MODEL, null, null, Mode.CALL, SessionMode.FRESH, null, Context.NONE,
                0, null, null, 0, 0, 0, null, null, false, false);
    }

    public static AgentCall withCapability(String capability) {
        return new AgentCall(null, capability, Pick.MODEL, null, null, Mode.CALL, SessionMode.FRESH, null, Context.NONE,
                0, null, null, 0, 0, 0, null, null, false, false);
    }

    /** The tool name the model sees. */
    public String name() {
        if (toolName != null && !toolName.isBlank()) return toolName;
        String target = agentType != null ? agentType : capability;
        String verb = mode == Mode.HANDOFF ? "hand_off_to_" : mode == Mode.START ? "start_" : "ask_";
        return verb + target.replaceAll("[^A-Za-z0-9_]", "_");
    }

    public Duration timeoutOrDefault() {
        return timeout == null ? DEFAULT_TIMEOUT : timeout;
    }

    public int maxDepthOrDefault() {
        return maxDepth <= 0 ? DEFAULT_MAX_DEPTH : maxDepth;
    }

    public int maxConcurrentOrDefault() {
        return maxConcurrent <= 0 ? DEFAULT_MAX_CONCURRENT : maxConcurrent;
    }

    public ApprovalRule approvalOrNever() {
        return approval == null ? ApprovalRule.never() : approval;
    }

    public AgentCall as(String name) {
        return new AgentCall(agentType, capability, pick, name, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall describedAs(String text) {
        return new AgentCall(agentType, capability, pick, toolName, text, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall mode(Mode m) {
        return new AgentCall(agentType, capability, pick, toolName, description, m, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall pick(Pick p) {
        return new AgentCall(agentType, capability, p, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall session(SessionMode m) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, m, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake, failTurn);
    }

    /** A session id given by a JSONata expression over {@code args}, {@code subjectId} and {@code caller}. */
    public AgentCall namedSession(String expression) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, SessionMode.NAMED, expression,
                context, contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake,
                failTurn);
    }

    public AgentCall context(Context c) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, c,
                c == Context.LAST && contextItems <= 0 ? 6 : contextItems, timeout, maxSpend, maxTokens, maxDepth,
                maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall lastMessages(int n) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr,
                Context.LAST, n, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake,
                failTurn);
    }

    public AgentCall timeout(Duration d) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, d, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall maxSpend(String amount) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, amount == null ? null : new BigDecimal(amount), maxTokens, maxDepth,
                maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall maxTokens(long n) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, n, maxDepth, maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall maxDepth(int n) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, n, maxConcurrent, approval, overrides, wake, failTurn);
    }

    public AgentCall maxConcurrent(int n) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, n, approval, overrides, wake, failTurn);
    }

    public AgentCall approval(ApprovalRule rule) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, rule, overrides, wake, failTurn);
    }

    public AgentCall overrides(Overrides o) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, o, wake, failTurn);
    }

    /** For {@link Mode#START}: start a turn of the caller when the answer arrives and the caller is idle. */
    public AgentCall wake(boolean w) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, w, failTurn);
    }

    public AgentCall failTurnOnError(boolean f) {
        return new AgentCall(agentType, capability, pick, toolName, description, mode, session, sessionExpr, context,
                contextItems, timeout, maxSpend, maxTokens, maxDepth, maxConcurrent, approval, overrides, wake, f);
    }
}
