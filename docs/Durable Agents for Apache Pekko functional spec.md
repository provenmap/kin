# Durable Agents for Apache Pekko: functional spec

Dec 14, 2026 · @Murali Krishna Ganta

Durable Agents is an open-source Java library that adds agents, durable workflows, tools and memory to Apache Pekko. Every agent session and workflow step is an event-sourced, cluster-sharded entity, so agents survive crashes and every decision can be replayed.

## Purpose, scope and positioning

**Goal.** Give JVM teams durable agents under Apache 2.0, built on the runtime they may already run. The commerce starter kit and the site edge node are its first two users; it must also be usable on its own.

**In scope.** Version 1 is the core. Versions 1.1 and 1.2 add the later blocks when the commerce kit's milestones reach the features that need them.

Version 1: the core

- Agent: one LLM task with session memory, tools and structured output
- Workflow runner: executes JSON graph specs, durably, step by step
- Tools: Java methods, gRPC tool services and remote MCP tools offered to the model
- Model access: many providers, retries and budgets, behind a gateway interface with LangChain4j as the default
- Session memory: short-term history per session
- Controls: human approval at workflow steps and at agent tool calls, limits, guardrail and eval hooks
- Replay: re-run a recorded session or workflow against a new model or prompt
- Dev viewer: a read-only page that shows running workflows, sessions, events and replay results

After version 1

- Version 1.1: parallel / join and compensation in the workflow runner; long-term memory, searchable across sessions
- Version 1.2: MCP endpoint, publishing a service's functions as MCP tools; the gRPC tool service definition frozen as a public contract

**Positioning.** The library is durability for agents, as a library. It runs inside the application's JVM and keeps its state in the application's own database, so there is no separate workflow server to run. The same code runs on one offline node and on a sharded cluster.

Two groups of projects sit nearby:

- **Agent frameworks on the JVM** (LangChain4j, Spring AI, Embabel, ADK-Java). This library does not compete on model integrations; it uses LangChain4j for those.
- **Durable execution engines** (Temporal, Restate, DBOS). A team can pair one of these with an agent framework and write the agent parts itself: recording model and tool calls, budgets, pinned prompt and model versions, replay against a new model. This library ships those parts, on a runtime that already provides event sourcing, sharding and clustering.

**Who it is for.** First, teams that already run Pekko or Akka. Second, any JVM team that wants durable agents without running a cluster or a workflow server; single-node mode exists for them.

**Clean-room rule.** The design comes from Pekko's own APIs and the authors' experience. No code, documentation or API text is copied from commercial agent platforms.

## Where it sits

The library sits between Pekko and the applications that use it. Applications see only its public API; they never reach into its internals.

&#91;embedded content: where Durable Agents sits · 3 users, 2 foundations\]

The commerce kit and the edge node are the first two users. A standalone example covers the third case: a JVM team adopting the library without either project.

**Run modes.** Application code is the same in both.

| Mode | What it needs | Used by |
| --- | --- | --- |
| Single node | One JVM and one database. No cluster setup. | The standalone example, laptops, an edge node |
| Cluster | Pekko Cluster with sharding across nodes | The commerce kit's core |

**Storage.** Events go to a Pekko Persistence journal. The default is Postgres through the R2DBC plugin; any Pekko Persistence plugin can replace it. Entities take snapshots so that a long session does not replay its whole history on recovery.

**Language.** Java 21 is the minimum. The public API uses records, sealed interfaces and pattern matching, so that an agent, its tools and its events are short to define.

## Building blocks

Each building block maps onto an existing Pekko module, so the library adds behaviour, not infrastructure.

| Block | Built on | Commerce kit uses it for | Edge node uses it for |
| --- | --- | --- | --- |
| Agent | Pekko Persistence (event-sourced entity), Cluster Sharding | The LLM steps of each virtual agent: shopping assistant, customer service, merchandising, replenishment, fulfilment planner, finance | Local re-planning with the local model |
| Workflow runner | Pekko Persistence, timers | Order, replenishment and returns flows | Site task flows |
| Tools | Java interfaces; Pekko gRPC client; MCP client | Domain commands (Java), contributor tools in TypeScript and Python (gRPC), integrations (MCP) | Robot and fleet commands |
| MCP endpoint | Pekko HTTP | Publishing store functions to external agents | Not used |
| Model access | Gateway interface; LangChain4j is the default implementation | Hosted and local models, budgets | Local model only |
| Memory | Persistence for sessions; Postgres with pgvector for long-term | Conversations, product and policy search | Site context, offline |
| Participants | Pekko Persistence, Cluster Sharding | Named approvers and escalation; robot entities for the fleet | Robot entities at the site |
| Payload store | A database table beside the journal | Prompt, response and tool payload text, erasable per customer | The same, local |
| Controls | Workflow nodes, tool approval rules and policy checks | Autonomy levels, approval limits, agent budgets | Limits set by the core |
| Replay | Event journal and payload store | Comparing a new model or prompt with recorded runs, before its evals | Testing local model releases |
| Dev viewer | Pekko HTTP, Persistence Query | Development and demos (the ops console is the production screen) | Development |

## Agent component

An agent is one LLM task with a fixed purpose. Each agent session is an event-sourced entity identified by agent type and session id, sharded across the cluster.

**Agent is the small unit.** An office role such as the commerce kit's customer service agent is not one agent in this sense. It is a workflow whose agent steps each run an agent. The kit calls the whole role a virtual agent; this spec uses "agent" only for the single LLM task.

**An agent definition declares**

- Its purpose and prompt template, versioned
- The tools it may call, with permission scopes and an approval rule for each
- The output schema it must return; invalid output is retried, then failed
- Its model choice and fallback model
- Its budget: maximum tokens and spend per call, per session and per day
- Its memory: how much session history to keep, and when to summarise it

**At runtime the agent**

- Records each model call and tool call as events, with model, token count and cost. The input and output text goes to the payload store; the event holds a reference to it and a hash of it.
- Calls models without blocking a thread, so a node can hold many waiting sessions
- Streams model tokens to the caller as they arrive. Tokens are not persisted one by one; the finished response is recorded as one event. If the node fails mid-stream, the call is made again and the caller is told to discard the partial text.
- Retries model and tool failures by policy, then reports a typed failure
- Stops and raises a control event when its budget runs out
- Emits OpenTelemetry traces and metrics for every model call, tool call and workflow step
- Can be paused, resumed or rolled back to a previous version by an operator

**Budgets.** Per-call and per-session budgets are checked inside the session entity. The per-day budget spans sessions, so a separate budget entity per agent type holds the day's count. A session reserves tokens and spend from it before each model call and returns what it did not use. The reply's size is not known before the call, so each call's maximum reply size is limited to what the per-call, session and daily budgets have left. A budget then holds, within the error of the input token estimate, even when several sessions draw on the same day.

**Agents never act directly on the world.** They act only through tools, and tools call domain commands, so the domain's own rules apply to agents as to humans.

## Tools and tool approval

A tool is a function the model may call. Three kinds are supported, and the model sees them the same way.

| Kind | Written in | How it is called |
| --- | --- | --- |
| Java method | Java, in the application | In process |
| gRPC tool service | Any language with gRPC; the library publishes the service definition | Pekko gRPC |
| MCP tool | Any MCP server | MCP client |

**Every tool declares**

- Its input and output schema
- Whether it only reads, or changes state
- Whether it is idempotent (used by durability rule 3)
- The permission scope a caller needs

**Approval rules.** Each tool an agent may call has an approval rule. The rule's mode and its limits are read from the application's policy at the time of the call, so they can change without a new agent version.

| Mode | What happens when the model calls the tool |
| --- | --- |
| Propose only | The tool does not run. The proposed call is recorded and handed to a human, who performs the action themselves. |
| Always ask | The session pauses until a human decides |
| Ask above a limit | A condition on the call's arguments (for example, refund amount above the limit) decides whether the session pauses |
| Never ask | The tool runs at once |

Read-only tools run without approval in every mode.

**A paused session** records an approval-requested event with the proposed call and the agent's stated reason, then holds no thread while it waits, for minutes or days. A human can approve, edit the arguments and approve, or reject. The decision is recorded with the human's identity. An approved call runs; a rejection is returned to the model as the tool's result, so the agent can tell the customer or try another route. An approval can time out and escalate, as a human task node does.

This is the same mechanism as the workflow's human task node, placed inside the agent's tool loop. Use the human task node when the workflow's design says a person must act at that step. Use an approval rule when the need depends on what the model chooses to do.

## Workflow engine and graph spec

One engine runs every workflow, whether a person drew it in a builder UI or a developer wrote it in code. Workflows are stored as a versioned JSON graph spec, which the library defines, validates and executes.

**Node types**

| Node | What it does |
| --- | --- |
| Agent step | Runs an agent with given inputs and returns its structured output |
| Tool call | Calls a domain command or an external tool, including MCP tools |
| Decision | Branches on state or on an agent step's output |
| Human task | Waits for approval or input from a named role; can time out and escalate |
| Task | Gives work to a participant chosen by capability (a person, an AI agent or a robot; see Participants); can be turned down, time out and escalate |
| External task | Sends work to an outside system (such as a robot fleet) and waits for its result |
| Timer | Waits for a duration or until a date |
| Event wait | Waits for a domain event |
| Subflow | Runs another workflow and returns its result |
| Parallel / join | Runs branches side by side and joins them |
| Plan | An agent writes the steps for this instance as a graph spec. The engine checks them against the tools, node types and limits the node allows, adds approval and undo steps, records the plan, and runs it as a child instance. See [plan-node-proposal.md](plan-node-proposal.md) |

**Data and conditions.** Each workflow instance has a JSON state document. A node declares which parts of the state it reads as input and where its output is written. Decision conditions and these mappings are expressions in one expression language, evaluated against the state. The validator checks every expression against the declared schemas before a spec can be published.

**Engine functions**

- Each step's start and finish is persisted before the next step runs. A crash resumes at the last finished step.
- Retries, timeouts and compensation (undo steps) are set per node.
- A workflow can wait for hours or days without holding a thread.
- Running instances stay on the version they started with; new instances use the newest published version.
- The graph spec schema is public and versioned, so any builder UI or code generator can produce it.

**Build order.** Sequential flows come first: agent step, tool call, decision, human task, timer, with retries and timeouts. Event wait, external task and subflow follow. These make up version 1. Parallel / join and compensation come in version 1.1, because their failure cases (one branch fails while another has already acted) need the most tests.

**Builder.** The library ships the schema, a validator and a test runner. A visual builder is an application on top: the commerce kit's builder (the existing LangGraph-style UI, with its backend changed to save and validate graph specs) is the first one. Changed 2026-12-24: the management console also edits a workflow step by step, with a form per step and buttons to add and remove steps; the graph lays itself out.

## Participants

Status, 2026-12-15: built in `durable-agents-core` (task node, directory, presence, triggers, robots), with these differences from the text below:

- There is no entity per person. A task's own entity holds its offer, acceptance and delegate; presence and workload live in Distributed Data; registrations live in the directory entity. Workload counts are approximate after a full cluster restart.
- Presence is not journaled. A person with no presence set yet can still be given work.
- A robot with a task counts as busy. When every robot with the capability is busy, the task goes to the role inbox named after the capability; tasks are not queued for the next free robot.
- A robot's task progress is not journaled, only accepted, done, failed and fault.
- A session started by a trigger shows its trigger only in the turn id (`trigger:<name>/<key>`); a workflow records it as "started by".
- Inbox lists are updated one message after a task opens or closes.

A participant is anything a workflow can give work to. There are three kinds. "Agent" on its own keeps its meaning in this spec: one LLM task.

| Kind | What stands for it in the cluster | Example |
| --- | --- | --- |
| AI agent | An agent session, or a workflow of agent steps (the commerce kit's virtual agent) | Returns classifier, replenishment planner |
| Robot | One entity per robot, paired one to one with the machine | A picking robot on a warehouse floor |
| Person | One entity per person, for human-in-the-loop work | A finance approver, a warehouse supervisor |

**One way to take work.** A workflow offers a task. The participant accepts it, queues it or refuses it, reports progress, then finishes or fails. Every participant has capabilities (for example "approve-refund" or "pick") and a presence (available, busy, away or offline, with the time it was last seen). A task node assigns work by capability, not by naming a role or a machine. A step can then move from a person to an AI agent, or back, by changing a policy and not the workflow graph. The commerce kit's autonomy levels are such policies.

**The kinds differ, and the differences stay visible.** Timeouts, acknowledgements and retry rules are set per kind, not hidden behind one interface.

| | AI agent | Robot | Person |
| --- | --- | --- | --- |
| Typical time to finish | Seconds | Minutes | Hours to days |
| Can be offline | No | Often | Yes: shifts, leave |
| Safe to retry a task | When its tools are idempotent | Only with an idempotency key the robot honours | No: ask again, never repeat |
| Replay | Re-run against a new model | Recorded result only | Recorded result only |

**Robots.** A robot's entity shows its state, and commands to the robot go through it.

- The entity is not the robot. Its state is what the robot last reported, and when. It never records that the robot did something until the robot confirms it.
- Commands carry an idempotency key and follow the same approval rules as tools. Commands for an offline robot are queued, then sent when it reconnects or expired.
- Position, battery level and other telemetry are kept as current state, not journaled. The journal holds task accepted, progress, done, failed, fault, online and offline.
- The entity sends tasks, never motor commands. Motion control and hard safety limits, such as an emergency stop, stay on the robot and the site edge node, whatever an agent or workflow asks for.

**People.** A person's entity represents them; it never acts for them. It holds their own inbox beside the role inboxes, their capabilities (for example "approve-refund up to 500"), their availability and delegate, and their current workload, so that tasks can be spread across people. Events refer to the person by id; names and contact details stay out of the journal, under rule 7.

**Triggers.** An AI agent can start on its own: an event trigger starts a session or workflow when a domain event arrives, and a schedule trigger starts one on a schedule. A trigger is recorded like any other start, so replay and the dev viewer see it.

**Directory.** A directory entity lists participants and finds them by kind, capability, location or presence; sharding alone cannot list its entities cheaply. Kinds are defined in code and registered at startup on every node. Instances (a new robot of a known model, a new person) are added at runtime through the directory. Kinds defined as data, versioned and validated like graph specs, come only when a real case needs them.

**What applications write.** The library runs every participant's entity, so it can enforce the durability rules. Applications do not extend Pekko behaviours; they supply small typed parts:

- For robots: a robot type, giving the state and report types, the initial state, how a report updates the state, which reports are task updates, and whether the robot can take a task; and a fleet connector, which sends tasks to the fleet system or edge node and receives reports.
- For people: a person directory, which reads capabilities and availability from the company's own systems (HR, calendar, identity provider).

**Identity.** Every participant has an identity and permission scopes. A robot or an AI agent calls tools with its own identity, and the audit trail shows which participant acted. Participants exchange work through recorded tasks and events, never through free-form chat between agents.

**Lifecycle.** A participant can be registered, retired and versioned while tasks are in flight. A retired participant's open tasks are reassigned, never dropped. A robot or edge node that reconnects after time offline sends what happened meanwhile, and the entity merges it without recording a task twice.

**Build order.** People and the task node first, because the commerce kit's approvals and escalations need tasks assigned to named people. Then triggers. Robots last, built with the edge node work and tested against the kit's fleet simulation.

## Durability and replay rules

These rules are what make the library different from other agent frameworks. Each one is covered by a test in the library's own suite.

1. **Record before moving on.** A model or tool result is persisted as an event before the next step starts.
2. **Never re-ask on recovery.** After a crash, recorded model and tool results are read from the journal, never called again.
3. **Mark the start, then the finish.** A step-started event is written before an external call. On recovery, a started model call with no finish is made again; it changes nothing outside and costs only tokens. A started tool call with no finish is retried only if its tool is marked idempotent; otherwise it goes to a human.
4. **Idempotency keys.** Every tool call carries a key derived from the workflow instance and step, so a retried call can be recognised by the receiving system. The library delivers a retried call with the same key; the effect happens once only if the receiver ignores a key it has already handled. A tool is marked idempotent only when its receiver does this.
5. **Versions are pinned.** Each recorded step names the agent version, prompt version and model used.
6. **Replay is read-only.** Replaying a session or workflow against a new model or prompt produces a comparison, never new business events. Replay never calls a real tool.
7. **Personal data stays out of events.** Events refer to customer data by id. Free text that can contain personal data (prompts, model responses, tool inputs and outputs) is kept in the payload store, keyed by the customer it belongs to. Erasing a customer deletes those rows and leaves the journal untouched. A session with erased payloads still shows its steps, models, token counts and costs, and is marked as not replayable.

**Replay modes**

| Mode | What it does | What it answers |
| --- | --- | --- |
| Step replay | Sends each recorded model call's input to the new model or prompt, one call at a time, and compares the output with the recorded one | Does the new model decide the same at each point? |
| Run replay | Re-runs the whole session or workflow from its first input. When the new run calls a tool with the same arguments as the recording, it gets the recorded result. At the first tool call that differs, replay stops and reports where the runs diverged. | Does the new model reach the same outcome, and if not, where does it turn off? |

Both modes write a replay report: per step, the recorded output, the new output, whether they match, and the token and cost difference. Reports can be read in CI and in the dev viewer.

**Replay is not an eval.** Replay compares a new model or prompt with what was recorded, and stops where the runs diverge. An eval lets the new run carry on past that point against a live test system and scores the outcome. Evals belong to the application, because only it has a test system to act on. The library gives them two hooks: start any agent or workflow with a named model and prompt version in place of the published one, and read the run's events and outcome when it ends.

## Dev viewer

A read-only web page, shipped as a separate module, that shows what the library is doing. It is for development and demos; it changes nothing except in demo mode, and it is not a management console.

| View | Shows |
| --- | --- |
| Workflow | The graph, with each step's state updating live |
| Cluster | Each node and the sessions and workflow instances it holds |
| Timeline | One session's events in order, with model, tokens and cost |
| Replay | A replay report: recorded run beside the new run, with the point of divergence marked |
| Participants | People, agents and robots with their presence, open tasks and capabilities; robots' last report; triggers and their next run |

**Demo mode.** With a flag set at startup, the cluster view has a "stop node" button, and the participants view can make a simulated robot fault or go offline. Stopping a node mid-workflow shows the instances moving to another node and resuming at the last finished step, with no model call repeated. Without the flag the button is absent.

The viewer is drawn in SVG and fed over server-sent events from Pekko HTTP, reading the journal through Persistence Query. It can be left out of a production build.

## Release plan

The library starts as a module inside the commerce kit's repository and moves to its own repository once its API has settled. This avoids maintaining two projects before either has users.

1. **Module in the kit.** Built alongside the kit, in its own package, with no dependency on any commerce code. The kit uses it only through its public API.
2. **Separate repository.** Split out after the kit's milestone 1, once the kit and the standalone example use it without API changes. Published to Maven Central under Apache 2.0.
3. **Community step (optional).** Once it has outside users, consider offering it to the Apache Pekko community as a module.

**Versions follow the kit's milestones**

| Version | Adds | Done when |
| --- | --- | --- |
| 1 | The core | The kit's milestone 1 runs entirely on it, and the checks below pass |
| 1.1 | Parallel / join, compensation, long-term memory | The kit's milestone 2 runs entirely on it |
| 1.2 | MCP endpoint, frozen gRPC tool contract | The kit's milestone 3 runs entirely on it |

The library does not wait for the whole kit. Version 1 ships when the kit's first slice runs on it.

**Version 1 is done when**

- The commerce kit's milestone 1 (two virtual agents, two flows, five demo scenarios) runs entirely on it
- A standalone example (one agent, one workflow, one MCP tool) runs from a single command in single-node mode
- The durability rules above pass their tests, including killing a node mid-workflow
- The dev viewer shows that example running, a node being stopped mid-workflow, and a replay report

## Out of scope and open questions

**Out of scope for versions 1 to 1.2**

- A hosted service. Changed 2026-12-20: a management console is now in scope as the module `durable-agents-console` (approvals, agents, policies with previews, second review and scheduled changes, workflows, participants, audit and erasure); see [governance-console-plan.md](governance-console-plan.md). The commerce kit's ops console builds on it. The dev viewer stays read-only.
- Its own model provider integrations (LangChain4j covers these)
- Stream processing for agents, A2A support and a visual builder with a free-drawing canvas. Changed 2026-12-24: editing a workflow's steps in forms is now in scope, in the management console; dragging steps and drawing lines by hand stays out
- A Scala API (Java first; Scala users can call the Java API)

**Open questions**

- [x] Project name: Durable Agents, described as "Durable Agents for Apache Pekko". The Pekko name stays out of the product name itself, as Apache's trademark policy asks. Package `com.provenmap.durableagents`, artifacts `durable-agents-*`.
- [ ] Expression language for decision conditions and data mappings: CEL, JSONata or another?
- [ ] Payload store: plain rows deleted on erasure, or rows encrypted with a per-customer key that is deleted on erasure?
- [ ] Long-term memory: Postgres with pgvector only, or a pluggable store from the start?
- [ ] Minimum Pekko version to support
- [ ] Which version adds participants, and in what order across versions 1 to 1.2
- [ ] Does the task node replace the human task and external task nodes, or sit beside them?
- [ ] Where robot entities live: in the core cluster, on the site edge node, or both with sync
- [ ] Where person data comes from: the application's own tables, or an identity provider through the person directory
