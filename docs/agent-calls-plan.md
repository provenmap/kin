# Agents calling agents: plan

Status: phases 0–3 built 2026-12-19 in `durable-agents-core` (`AgentCall`, `CallContext`, `ReplyTarget.ToSession`, the agent-call paths in `AgentSessionEntity`), tested in AgentCallTest (13 tests) and SerializationTest. Phase 4 (viewer) was built as viewer phase 4, 2026-12-20: the call tree and waterfall in the Sessions view and the step drawer; agent calls and hand-offs were already edges on the work map. Differences from this plan:

- Context is `NONE`, `LAST(n)` or `TRANSCRIPT`. A `SUMMARY` context, which needs its own model call, is not built.
- Delegated cost always counts against the caller's per-session budget; there is no per-grant switch to turn that off.
- The called turn's span is not yet a child of the caller's span (`traceParent` is not sent).
- A capability grant reads the agents from the agent registry (every node has the same definitions), not from the directory, so the list is known without a round trip. `LEAST_BUSY` uses the directory's workload counter.
- Approval for a call uses the same task as a tool approval; the task's title names the agent and its purpose.
- `failTurn` is the builder's `failTurnOnError(true)`.

An agent can call another agent the way it calls a tool. The model sees the other agent as a tool, calls it with arguments, and gets the other agent's answer back as the tool result. It can also start another agent without waiting, or hand the whole conversation over to it.

Every call is a real turn of the other agent, in its own session, with its own history, budget, approvals and record. Calls are persisted on both sides. A crash on either node does not lose or repeat a call.

## What exists today

- An agent calls only the tools granted to it ([AgentDefinition.java](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/AgentDefinition.java)). There is no grant for an agent.
- A turn's result goes to one of three places: nowhere, an actor, or a workflow step ([ReplyTarget.java](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/ReplyTarget.java)). The target is persisted in the active turn, so a workflow gets its result even after a crash.
- A session never re-runs a finished turn. A repeated `StartTurn` with the same turn id is answered from the record. A repeat while the turn is still running is ignored ([AgentSessionEntity.java:217-235](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/internal/AgentSessionEntity.java#L217-L235)).
- A turn runs its tool calls one at a time. The `TOOLS` phase drives the first unfinished call and returns ([AgentSessionEntity.java:446-451](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/internal/AgentSessionEntity.java#L446-L451)).
- There is no way to cancel a running turn.
- A tool written by hand can call `runtime.agents().ask(...)` today. If the caller's node fails while the other turn is running, the retry hangs until it times out. The other turn also isn't linked to the caller anywhere.

## What it does

### Three ways to call

| Mode | What the caller's model sees | What happens |
|---|---|---|
| `CALL` | A tool that returns the other agent's answer | The caller's turn waits. The other agent's output becomes the tool result. |
| `START` | A tool that returns `{callId, status: "started"}` at once | The caller's turn carries on. The other agent's answer arrives later in the caller's session as a message. It can optionally start a new turn of the caller. |
| `HANDOFF` | A tool that ends the conversation on the caller's side | The caller's turn ends. The other agent takes over the conversation, and its answer goes to whoever was waiting for the caller: an actor, a workflow step, or another agent. |

`CALL` covers "ask a specialist". `START` covers long work such as research, or a robot or person somewhere down the chain. `HANDOFF` covers routing: a triage agent passes the customer to the returns agent.

### Choosing the agent

- **By name.** `.agent("refund-approver")` gives the caller one tool for that agent.
- **By capability.** `.agents(capability("approve-refund"))` gives one tool whose `agent` argument is limited to the registered agents with that capability, as listed by the directory (`Directory.find`, kind `AGENT`). The list is read when the turn starts, so newly registered agents appear without a redeploy.
- **Let the runtime pick.** `.agents(capability(...)).pick(LEAST_BUSY)` hides the choice from the model. The runtime uses the same presence and workload signals as task assignment.

### Sessions

- `FRESH` (default): each call gets a new session, so the called agent starts with no history.
- `PER_CALLER`: one session per pair of caller session and called agent, so the called agent remembers earlier calls from the same caller. For example, a support agent can ask the pricing agent a follow-up.
- `NAMED`: a session id given by an expression over the arguments and the caller's subject, such as `'order-' & args.orderId`. Several callers then share one conversation with the called agent.

### What the called agent receives

- **Arguments.** The model's arguments are checked against the called agent's input schema. That schema is a new, optional `inputSchema` on `AgentDefinition`. Without one, the input is `{request: string}`.
- **Context**, chosen per grant:
  - `NONE` (default)
  - `SUMMARY`: a short summary of the caller's conversation, made by the existing summariser
  - `LAST(n)`: the caller's last n messages
- **Subject.** The caller's subject id is passed on, so data rules and erasure cover both sessions.

### What the caller gets back

- The tool's description is the called agent's `purpose`. Its output schema is the called agent's `outputSchema`.
- On success, the result is the called agent's output.
- On failure, the result is `{error, failureKind}`, for example a budget being exceeded, a timeout, a refused call or a cancelled turn. The model sees the error and decides what to do next. The caller's turn does not fail unless the grant says `failTurn`.

### Several calls at once

When the model asks for several tools in one response, they run at the same time. This applies to all tools, not only agents. The results go into the history in the order the model asked for them, so replay stays deterministic. An agent can turn this off with `.sequentialTools()`.

### Limits

All limits are set on the grant, with defaults on the runtime:

- **Depth.** The call chain is carried in `StartTurn`. A call deeper than `maxDepth` (default 3) is refused with an error result.
- **Cycles.** Calling a session that is already in the chain is refused. Calling the same agent type in a different session is allowed, up to the depth limit.
- **Fan-out.** At most `maxConcurrent` calls are open per turn (default 4). Further calls wait.
- **Time.** If a call hasn't finished after `timeout`, the caller gets an error result and the called turn is cancelled.
- **Spend.** `maxSpend` and `maxTokens` per call are passed down as a cap. The called turn stops with `BUDGET_EXCEEDED` when it reaches the cap, and the cap covers its own calls too. The called agent's cost is added to the caller's turn as a separate delegated cost. It counts against the caller's per-session budget unless the grant turns that off. The daily budget of each agent type still applies to its own spending.
- **Approval.** The grant's `ApprovalRule` works as it does for tools. For example, `above("args.amount > 500", "finance")` asks a person before the other agent is called at all. Approvals inside the called agent still apply, and while one is pending the caller's call shows as waiting.
- **Cancelling.** When a caller's turn fails, times out or is cancelled, its open calls are cancelled too, all the way down the chain.

## How it works in code

### New and changed types

- **`AgentDefinition.Builder`:** `agent(String)`, `agent(AgentCall)`, `agents(AgentSelector)`, `inputSchema(JsonNode)`, `sequentialTools()`.
- **`AgentCall`:** a builder holding:
  - the target (a name or a capability selector)
  - `as` (the tool name, by default `ask_<agent>`)
  - `mode`, `session`, `context`
  - `timeout`, `maxSpend`, `maxTokens`, `maxDepth`, `maxConcurrent`
  - `approval`, `overrides`, `failTurn`, `wake` (for `START`)
- **`ReplyTarget.ToSession(agentType, sessionId, turnId, toolCallId, callId)`:** a fourth reply target. Like `ToWorkflow`, it is persisted in the called turn, so the answer arrives even if either node fails in between.
- **`StartTurn`:** gains `CallContext(chain, depth, spendCap, tokenCap, traceParent)`. It is null for turns that don't come from another agent.
- **`SessionCommand`:**
  - `AgentCallFinished(toolCallId, callId, TurnResult)`, sent by the called session
  - `CancelTurn(turnId, reason)`
  - `AgentResultArrived`, used by `START` when the caller is idle
- **`SessionEvent`:**
  - `AgentCallStarted(turnId, toolCallId, callId, agentType, sessionId, childTurnId, mode)`
  - `AgentCallFinished`
  - `TurnHandedOff(turnId, toAgent, toSession, childTurnId)`
  - `TurnCancelled`
  - `DelegatedCostAdded`
- **`TurnResult`:**
  - gains status `CANCELLED`
  - gains `handedOffTo`
  - gains `delegatedCost`, kept separate from `cost`
- **`ToolItem`:** gains `kind` (`TOOL` or `AGENT`) and the called session's coordinates. Agent calls use the existing statuses: `PENDING`, `AWAITING_APPROVAL`, `RUNNING`, `DONE`.

### The caller's side

In [AgentSessionEntity.java](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/internal/AgentSessionEntity.java):

1. **Building the request.** `buildRequest` (around line 1141) adds one tool spec per agent grant, built from the called agent's definition. For a capability grant, it builds one spec with an `agent` enum.
2. **Checking a call.** `handleToolRequest` (around line 804) checks the grant and the arguments as now, then applies the approval rule. A `CALL` or `START` then persists `AgentCallStarted` and sends `StartTurn` with a `ToSession` reply target. The called turn's id is derived from the caller's entity, turn and tool call ids, so it is the same on every retry.
3. **Recovery.** For an agent call in `RUNNING`, recovery sends the same `StartTurn` again. That is safe: a finished turn answers from its record, and a running turn already holds the persisted `ToSession` target. This fixes the hang a hand-written tool has today.
4. **The answer.** `AgentCallFinished` is handled like `onToolReplied`: store the output, persist `ToolCallFinished`, and add the delegated cost.
5. **Hand-off.** `HANDOFF` persists `TurnHandedOff`, sends `StartTurn` to the other agent with the caller's own reply target, and ends the caller's turn with status `HANDED_OFF`. A workflow step that started the caller gets its result from the agent that finished the conversation.
6. **Idle callers.** For `START`, if the caller has no active turn when the answer arrives, the session persists `AgentResultArrived` into its history. With `wake`, it then starts a turn. If a turn is active, the result waits until that turn ends.

### The called agent's side

- `deliverResult` ([AgentSessionEntity.java:1066](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/internal/AgentSessionEntity.java#L1066)) gains a `ToSession` branch that sends `AgentCallFinished` through sharding.
- The budget check before each model call also checks the `CallContext` caps.
- `CancelTurn` ends the active turn with `TurnCancelled` and cancels the turn's own open calls.

### Parallel tool calls (needed first)

- The `TOOLS` phase drives every unfinished item instead of returning after the first.
- `issued` already tracks calls per call id, so several calls can be in flight at once.
- Results stay ordered by tool call id when the next model request is built.
- Approval tasks for several calls open at the same time.
- This change also affects ordinary tools. Each agent can opt out with `sequentialTools()`.

### Telemetry, activity and viewer

- The called turn's span is a child of the caller's tool span, through `traceParent` in `CallContext`.
- The activity stream gains `AgentCallStarted`, `AgentCallFinished`, `TurnHandedOff` and `TurnCancelled`.
- Viewer:
  - a turn shows its agent calls as links to the called sessions
  - a **call tree** for a turn shows each call with its agent, status, time and cost, down the whole chain
  - hand-offs show as an arrow from one session to the next
- `Replay` uses recorded agent-call results as it does recorded tool results, so replaying a caller never re-runs the agents it called. Replaying a called session works on its own.

### Workflows and plans

- An agent node in a workflow can call other agents through its grants. The workflow gets only the final answer, and the call tree is reachable from the step.
- A plan node's `allow.agents` limits the agents that plan steps name. It does not limit the agents those agents call: their grants do. If that turns out to be too loose, add `allow.agentCalls: false`.

## Phases

| Phase | Scope | Done when |
|---|---|---|
| 0. Groundwork | Parallel tool calls with ordered results; `CancelTurn`; `CallContext` in `StartTurn` | Existing tests pass; new tests cover parallel tools, results kept in order, and cancelling during a model call, a tool call and an approval |
| 1. Call | `CALL` mode by name; `FRESH` sessions; `ToSession`; recovery; depth and cycle checks; timeout; spend caps; delegated cost | An agent calls another and gets its answer; killing either node during the call neither loses nor repeats it; a cycle and too deep a chain are refused; a cap stops the called turn |
| 2. Choice and context | Capability grants and `pick`; `PER_CALLER` and `NAMED` sessions; `inputSchema`; `SUMMARY` and `LAST(n)` context; approval on the grant | A capability tool lists the registered agents; follow-up calls reuse a session; an approval rule blocks a call until decided |
| 3. Start and hand-off | `START` with `wake`; `HANDOFF` to any reply target; cascading cancel | A started call's answer reaches an idle caller and wakes it; a hand-off from a workflow step returns the final agent's answer to the step |
| 4. Visible | Call tree and links in the viewer; nested spans; activity events; replay of callers; example and docs | The example's triage agent consults and hands off, and the viewer shows the tree; the spec and README describe it |

The example would gain a `support-triage` agent. It consults `returns-planner` and a new `pricing` agent at the same time, and it hands a refund dispute to `refund-approver`.

## Tests to add

- **AgentCallTest:**
  - call and answer
  - parallel calls
  - an error result for a failed call
  - timeout and cancel
  - depth and cycle refusals
  - spend cap
  - delegated cost
  - approval on the grant
  - capability selection
  - each session mode
  - `START` with and without `wake`
  - hand-off from an `ask`, from a workflow step, and from another agent
- **Recovery:** stop the caller's node during a call; stop the called agent's node during a call; stop either node during an approval inside the called agent.
- **SerializationTest:** `ToSession`, `CallContext` and the new events round-trip through Pekko serialization.
- **ReplayTest:** a caller replays without calling the agents it called.

## Decisions to make

1. **Parallel tool calls by default.** Recommended: on, with `sequentialTools()` to opt out. Most model providers already send several tool calls in one response and expect them to run together.
2. **Should delegated cost count against the caller's per-session budget?** Recommended: yes by default, so one budget bounds the whole tree.
3. **Should a `START` answer wake an idle caller?** Recommended: only when the grant sets `wake`. A turn nobody asked for spends money.
4. **One tool per agent, or one generic tool?** Recommended: one tool per named agent, which gives the model the clearest descriptions. Use the capability form when the list should follow the directory.
5. **The spec's line on agents.** The spec says participants exchange work "never through free-form chat between agents". That line changes to say that agents call each other through grants, and that each call is recorded on both sides.
