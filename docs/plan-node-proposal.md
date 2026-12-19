# Plan node: workflows an agent plans at run time

Status: built, 2026-12-15, in `durable-agents-core` (`PlanCompiler`, `PlanDiff`, the plan node in the workflow engine), tested in PlanNodeTest and used by the example's `resolve` step. Differences from this proposal:

- On a re-plan, the failed plan's own compensation runs first; the planner is then told which steps had finished.
- The dev viewer shows a plan as its child instance, one click from the plan node, not drawn beneath the node.
- Two rules are not enforced: that a plan's expressions read only its input and earlier steps' outputs, and that a plan carries no free text.

Today a workflow's graph is drawn in advance. Agents decide inside steps: an agent step chooses its own tool calls, and a decision node can branch on an agent's output, but every instance follows a route someone drew. This note proposes a **plan node**: an agent writes the steps for this instance, the library checks them, records them, and runs them with the same durability as a drawn graph.

## Why a plan node, when agents already call tools

An agent's tool loop runs inside one turn. It suits quick calls: look up an order, check stock, issue a refund. It cannot wait two days for a carrier, set a timer, wait for a domain event, or run compensation when a later step fails. Those are workflow nodes.

A plan node gives the agent the workflow's nodes as its building blocks. The agent decides the route; the engine keeps every guarantee it gives a drawn graph:

- Each step's start and finish is recorded; a crash resumes at the last finished step.
- A finished model or tool call is never repeated on recovery.
- Tool calls carry idempotency keys; a non-idempotent tool that stopped mid-call goes to a person.
- Replay can compare the plan a new model writes with the recorded one.

| Use | When |
| --- | --- |
| Drawn graph | The route is known and must be the same every time, for example where money moves and auditors read the graph |
| Agent step with tools | A few quick tool calls inside one answer |
| Plan node | The route depends on the case, and the steps include waiting for people, outside systems, timers or events |

## How it works

1. **Plan.** The plan node runs its planner agent with the goal and the node's input. The planner's output schema is a restricted graph spec: only the node types, tools, agents and subflows the plan node allows.
2. **Check.** The library turns the answer into a graph spec and runs `SpecValidator` plus the plan node's own rules (below). A plan that fails is sent back to the planner with the errors, as an invalid agent output is today, up to a set number of times. Then the step fails, and `onError` applies.
3. **Add the guardrails.** The engine, not the planner, inserts the approval steps and compensation that the allowed tools require. The planner cannot remove or reorder them.
4. **Approve the plan (optional).** If the node says so, a person sees the plan as a graph and approves, edits or rejects it before anything runs.
5. **Record.** `PlanAccepted` is persisted with a reference to the plan in the payload store and its hash, the planner's agent and prompt versions, and the model. On recovery the recorded plan is used; the planner is never asked again.
6. **Run.** The plan runs as a child instance, `<instance>~<step>`, the same way a subflow does today. Its result becomes the plan node's output.

## The node in a spec

Field names are illustrative.

```json
{
  "id": "resolve",
  "type": "plan",
  "name": "Resolve the exception",
  "agent": "returns-planner",
  "goal": "Resolve this return so the customer is refunded or gets a replacement, at the lowest cost to the store",
  "input": "{'orderId': input.orderId, 'reason': input.reason, 'amount': input.amount, 'classification': state.classify}",
  "allow": {
    "nodeTypes": ["tool", "agent", "decision", "human", "external", "event", "timer", "parallel", "join", "end"],
    "tools": [
      { "tool": "carrier_tracking" },
      { "tool": "warehouse_reserve_replacement", "compensate": "warehouse_release_replacement" },
      { "tool": "issue_refund", "approval": { "when": "args.amount > 50", "role": "finance" }, "compensate": "reverse_refund" },
      { "tool": "notify_customer" }
    ],
    "external": ["carrier"],
    "events": ["parcel-received"]
  },
  "limits": { "maxSteps": 12, "maxPlanAttempts": 3, "timeout": "P7D" },
  "approvePlan": { "role": "returns-lead", "when": "input.amount > 200" },
  "replan": { "maxTimes": 1 },
  "next": "done"
}
```

A plan the planner might write for a damaged, high-value parcel (the engine adds the approval before `issue_refund`):

```json
{
  "start": "track",
  "nodes": [
    { "id": "track", "type": "tool", "tool": "carrier_tracking", "input": "{'orderId': input.orderId}", "next": "claim" },
    { "id": "claim", "type": "external", "system": "carrier", "input": "{'orderId': input.orderId, 'kind': 'damage-claim'}", "timeout": "P3D", "next": "both" },
    { "id": "both", "type": "parallel", "paths": ["refund", "tell"], "join": "joined" },
    { "id": "refund", "type": "tool", "tool": "issue_refund", "input": "{'orderId': input.orderId, 'amount': input.amount}", "next": "joined" },
    { "id": "tell", "type": "tool", "tool": "notify_customer", "input": "{'orderId': input.orderId, 'message': 'refund'}", "next": "joined" },
    { "id": "joined", "type": "join", "next": "end" },
    { "id": "end", "type": "end", "result": "{'outcome': 'refunded'}" }
  ]
}
```

For a low-value wrong item, the same node might produce three steps: reserve a replacement, tell the customer, end.

## Plan rules

On top of `SpecValidator`'s checks:

- Only the allowed node types, tools, agents, external systems, events and subflows appear.
- No more than `maxSteps` nodes. No plan node inside a plan.
- Every node is reachable from the start, and every path ends at an end node.
- Expressions read only the plan's input and the outputs of earlier steps.
- Text that reaches a customer or a person comes from state through expressions, not free text written into the plan. Plans then hold no personal data, and the payload store keeps whatever they read.

## Guardrails that do not depend on the plan

- **Approvals.** A tool's approval rule lives on the plan node's `allow` list. The engine inserts a human approval before each such tool node, evaluated on the call's arguments at run time.
- **Compensation.** A tool's `compensate` is attached by the engine. If the plan fails after the tool ran, the undo runs as it does in a drawn graph.
- **Limits.** `maxSteps`, `maxPlanAttempts` and `timeout` bound the plan. The planner's agent budget bounds its model spend.
- **Tool permissions.** A plan's tool calls are made by the workflow, exactly as a drawn graph's are, with the same caller and permission checks. The planner never calls the plan's tools itself.
- **Plan approval.** `approvePlan` puts a person between planning and running when the case calls for it.

## Re-planning

With `replan`, a step that fails after its retries does not fail the plan node at once. The planner is asked again with the goal, the steps that finished and their outputs, and the step that failed. Its new plan covers the remaining work only:

- Finished steps are never run again; they are recorded facts.
- The new plan is checked and recorded as plan version 2 of the same step.
- Steps from the old plan that were running are cancelled first, and their compensation runs if they had acted.

Without `replan`, a failed step fails the plan node, and the parent workflow's `onError` and compensation apply.

## Replay

- **Step replay** sends the recorded planning call to the new model or prompt and compares the plans: steps added, removed, reordered, and tools whose arguments changed.
- **Run replay** stops at the first difference between the recorded plan and the new one. Replay never runs the plan's tools (rule 6), so a different plan is reported, not executed.
- The report shows the two plans as graphs side by side, with the differences marked.

## Dev viewer

- The plan node draws as one node until its plan is accepted, then shows the plan's graph beneath it, growing live as steps run. Plan version 2 after re-planning draws beside version 1.
- Clicking the plan node shows the planner's path, as agent steps do now.
- The child instance `<instance>~<step>` also appears in the workflow list, as subflows do today.

## Building it

| Part | Where | Size |
| --- | --- | --- |
| Plan node fields, schema and validation | `NodeSpec`, `graph-spec.schema.json`, `SpecValidator` | Small |
| Restricted plan schema given to the planner as its output schema | New `PlanSchemas`, from the node's `allow` list | Medium |
| Planning, checking with feedback, guardrail insertion, `PlanAccepted` | `WorkflowEntity`, new `PlanCompiler` | Large |
| Running a spec given inline (subflows today start only published specs) | `Services.startSubflow`, `WorkflowCommand.Start` | Small |
| Plan approval as a human task showing the plan | `HumanTask`, viewer | Medium |
| Re-planning | `WorkflowEntity` | Medium |
| Plan replay and plan diff | `Replay`, `ReplayReport` | Medium |
| Viewer: plan graph under the node | `app.js` | Medium |
| Example: a `resolve` plan node for exceptional returns, with `returns-planner` scripted in the demo model | example | Small |

**Tests**

- A plan is recorded once; a crash after `PlanAccepted` resumes the same plan without asking the planner again.
- A plan using a tool or node type outside `allow`, over `maxSteps`, or with an unreachable node is sent back with the errors, then fails the step after `maxPlanAttempts`.
- An approval is inserted before `issue_refund` even when the plan does not ask for one, and holds the refund until a person decides.
- A later failure runs the compensation of tools the plan already ran.
- Re-planning keeps finished steps and never runs them again.
- `approvePlan` holds the plan until a person approves; an edited plan is checked again before it runs.
- Replay against a different model reports the plan difference and calls no tool.

## Open questions

- [ ] Are decision nodes allowed in plans, or should the planner choose the branch itself and re-plan when it is wrong?
- [ ] How large a plan schema can models follow reliably, and should the planner see node examples as well as the schema?
- [ ] Where plans are stored: the payload store (erasable with the subject, as proposed) or the spec store (permanent, versioned)?
- [ ] When the planner sees a finished plan's outcomes, should it learn from them (long-term memory), or stay stateless?
- [ ] Which version adds the plan node, given the spec puts parallel/join and compensation in 1.1 and the plan node depends on both?
