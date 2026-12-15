# AI-native commerce starter kit: functional spec

Dec 10, 2026 · @Murali Krishna Ganta

The kit runs a complete online store as one AI-native organisation: virtual agents do most office jobs, simulated robots run the warehouse, and humans approve what matters. It is open source and built to be forked and used, not only demoed.

## Purpose and scope

**Goal.** Show architects and senior technical leads a working answer to one question: how should a business system be built when agents and robots do much of the work? The answer the kit demonstrates is durable, event-sourced workflows, agents with explicit limits, and a full audit trail of every decision.

**In scope**

- A storefront where customers browse, ask questions and place orders
- Order, stock, warehouse, procurement, customer service and finance processes, end to end
- Virtual agents for office roles, each with defined tools and approval limits
- A simulated warehouse with a robot fleet that picks, packs and moves stock
- A visual workflow builder and a runtime that executes its workflows
- An ops console for humans to watch, approve, intervene and replay
- SDKs and contracts so contributors can add agents, tools and robot behaviours without touching the core

**Assumptions**

- Robots are simulated. The robot interface is ROS 2, so a physical robot can be connected later without changing the core.
- The core runtime is Java on Apache Pekko (Option B). Contributor-facing parts are TypeScript and Python.
- The kit must run on one laptop with local LLMs and no paid API keys, and scale out on Kubernetes.
- One store, one warehouse, one currency in the first release.

## Users and actors

Four kinds of actor work in the system. Every action by any of them is recorded as an event with the actor's identity.

| Actor | Kind | What they do | Interface |
| --- | --- | --- | --- |
| Customer | Human, external | Browses, asks questions, orders, returns | Storefront, shopping assistant |
| Ops manager | Human, internal | Sets policies and limits, approves escalations, handles exceptions | Ops console |
| Warehouse supervisor | Human, internal | Watches the floor, pauses robots, reassigns tasks | Ops console, warehouse map |
| Finance controller | Human, internal | Approves refunds and purchase orders above limits, reviews reconciliation | Ops console |
| Workflow designer | Human, internal | Builds and versions workflows | Workflow builder |
| Virtual agent | Software | Performs an office role within its tools and limits | Runtime, via LLM gateway and tools |
| Robot | Simulated machine | Moves, picks, packs, charges | ROS 2 bridge |
| External agent | Software, third party | Operates the store through published tools, with granted permissions | MCP server |
| Supplier | External system | Receives purchase orders, confirms, ships | Supplier simulator, API |
| Carrier | External system | Collects parcels, reports delivery status | Carrier simulator, API |

Suppliers and carriers are simulated in the first release so the kit runs without outside accounts.

## Business capabilities

The store is split into seven domains. Each domain owns its data as event-sourced entities and publishes domain events; no domain writes to another's state.

| Domain | Owns | Key functions | Main events |
| --- | --- | --- | --- |
| Catalogue | Products, prices, content | Create and edit products; set prices; search by text and meaning | ProductPublished, PriceChanged |
| Ordering | Carts, orders, payments | Cart, checkout, payment capture (simulated provider), order status, cancellation | OrderPlaced, PaymentCaptured, OrderCancelled |
| Inventory | Stock per SKU and bin location | Reserve, release, adjust, count; low-stock alerts | StockReserved, StockReleased, StockLow |
| Fulfilment | Pick, pack and ship tasks | Turn orders into warehouse tasks; batch picks; hand over to carrier | PickTaskCreated, OrderPacked, ParcelShipped |
| Procurement | Suppliers, purchase orders | Forecast demand; raise, approve and track purchase orders; receive goods | PurchaseOrderRaised, GoodsReceived |
| Customer service | Cases, conversations | Answer questions; track orders; returns and refunds | CaseOpened, ReturnApproved, RefundIssued |
| Finance | Ledger, reconciliation | Record revenue, refunds and costs; reconcile payments against orders; daily close | LedgerEntryPosted, ReconciliationFailed |

Every function in this table can be performed by a human in the ops console, a virtual agent, or an external agent through MCP. The domain enforces the same rules whoever acts.

## End-to-end flows

Four flows carry the store. Each is a workflow in the engine, so each step is persisted and every exception has a defined owner.

**Order to delivery**

&#91;embedded content: order to carrier · 5 steps, 4 exception paths\]

Where stock is short or a robot fails, the order waits and resumes from the same step; nothing restarts from the beginning.

**Replenishment**

1. Inventory raises StockLow for a SKU.
2. The replenishment agent checks the forecast and open orders, then drafts a purchase order.
3. Above the value limit, a finance controller approves it.
4. The supplier confirms and ships; robots put the goods away.
5. GoodsReceived releases stock to orders waiting for it.

**Returns and refunds**

1. The customer asks to return an item, through the assistant or the storefront.
2. The customer service agent checks the return policy and approves, or escalates above its limit.
3. The carrier collects the parcel; a robot receives it and an inspection step records its condition.
4. The refund is issued and finance posts the ledger entry.

**Exceptions**

Any step that fails after its retries opens a case for the human role that owns it, with the full history attached.

## Virtual agents

Each virtual agent is an office role: a workflow with an LLM at some of its steps, a fixed set of tools, and limits above which it must ask a human. Limits are policy settings in the ops console, not prompt text.

The Durable Agents spec uses "agent" for a smaller thing: one LLM task, run by an agent step in a workflow. A virtual agent here is a graph spec with one or more of those steps.

| Agent | Job | Tools it may call | Needs human approval when |
| --- | --- | --- | --- |
| Shopping assistant | Helps customers find products and answers questions | Catalogue search, stock check, order status | Never: read-only |
| Customer service agent | Handles cases, returns and refunds | Order lookup, approve return, issue refund, message customer | Refund above the set limit; customer asks for a human |
| Merchandising agent | Adjusts prices and promotions | Read sales and stock, propose price change, schedule promotion | Any price change beyond the set percentage |
| Replenishment agent | Keeps stock at target levels | Read forecast and stock, raise purchase order | Purchase order above the set value; new supplier |
| Fulfilment planner | Orders and batches warehouse work | Create pick tasks, set priority, assign to fleet | Shipping promise at risk for more than the set number of orders |
| Finance agent | Reconciles payments and runs the daily close | Read ledger, payments and orders; post adjustments | Any adjustment; any unexplained difference |

**Rules for all agents**

- An agent acts only through tools. Tools call domain commands, so domain rules apply to agents as to humans.
- Every LLM call, tool call and decision is recorded as an event with model, cost and the agent's version. The input and output text is kept in the Durable Agents payload store, linked from the event, so it can be erased for one customer without changing the journal.
- An agent's output is never re-generated on recovery. Replay reads the recorded result.
- Each agent has a budget: maximum tokens and spend per day. Over budget, it stops and raises a case.
- A human can pause any agent, take over a running case, or roll back to a previous agent version.

## Warehouse robots and simulation

The warehouse runs in simulation at two levels of detail. The core treats every robot the same way, whichever level it runs in.

| Level | What it simulates | Built with | Used for |
| --- | --- | --- | --- |
| Fleet | A 2D grid warehouse: aisles, bins, stations, chargers; many robots | Pekko actors inside the core | Scale tests, agent coordination, laptop demos |
| Physical | A 3D warehouse with real navigation and sensors; a few robots | ROS 2, Gazebo, Open-RMF for fleet traffic and task allocation | Realism, robotics contributors |

**Robot functions**

- Accept a task: move to bin, pick item, carry to pack station, put away received goods, go to charger
- Report position, battery, load and task progress as events
- Fail realistically: low battery, blocked aisle, dropped item, robot offline
- Respond to supervisor commands: pause, resume, send home, take out of service

**Warehouse functions**

- Live map in the ops console with robot positions, tasks and blocked areas
- Task allocation by the fulfilment planner; traffic control by the fleet layer
- Reassignment when a robot fails mid-task, with no task lost or done twice
- Stock moves recorded in Inventory only when a robot confirms the physical step

NVIDIA Isaac Sim is an optional extension for contributors with suitable GPUs. It is not required to run the kit.

## Site edge node (boundary)

Each warehouse can run an optional site edge node: an on-site module that runs the robots, makes routine decisions with a local model, and keeps working when the link to the core is down. It is planned for phase 2; the store runs end to end without it. Its full specification is in Doc.

This spec fixes only the boundary between the edge node and the core.

- **Authority:** the edge owns physical facts (what was picked, where stock is, robot state). The core owns business facts (orders, prices, payments, promises, policies). Neither side edits the other's facts.
- **Contract:** edge and core exchange domain events in both directions over the sync link, plus signed releases (models, workflows, safety rules) from core to edge.
- **Offline:** the edge keeps its own event journal and sends its backlog on reconnect. Each event is applied once.
- **Clashes:** when facts from both sides conflict (an order cancelled after it was packed), the core starts a compensation task. Nothing is overwritten.
- **Without an edge node:** the core's fleet simulation plays the edge's role, using the same events, so the rest of the system does not change.

## Workflows and agents

Every workflow and agent in the store runs on Durable Agents, a separate open-source library on Pekko specified in Doc. That spec defines how workflows and agents run: node types, durability and replay. This section covers only what the store adds.

- Every process in the end-to-end flows is a graph spec executed by Durable Agents.
- Robot tasks use the Durable Agents external task node, connected to the fleet simulation or a site edge node.
- The workflow builder is the store's visual editor for graph specs: draw, validate, test against recorded scenarios, publish, version, roll back, and step through any running or finished instance.
- The existing LangGraph-style builder (UI and Node.js backend) is the starting point. Its backend changes from running graphs to saving and validating graph specs.

## Human oversight and ops console

Humans set the limits, approve what crosses them, and can stop anything. The ops console is where they do it.

**Console screens**

- **Overview:** orders today, shipping promises at risk, open cases, agent spend, robot fleet status
- **Approvals inbox:** every pending human task, with the agent's reasoning, the data it used and its proposed action; approve, edit and approve, or reject
- **Agents:** each agent's status, version, budget used, recent decisions; pause, resume, roll back
- **Warehouse map:** live robot positions, tasks and faults; pause a robot or an area
- **Order timeline:** every event for one order, from cart to delivery, showing who or what acted at each step
- **Policies:** approval limits, agent budgets, autonomy level per agent

**Autonomy levels** (set per agent)

1. Suggest: the agent proposes, a human performs every action
2. Approve: the agent acts after a human approves each action
3. Limited: the agent acts alone below its limits, asks above them
4. Full: the agent acts alone; humans review afterwards

New agents start at level 2. Moving an agent up a level is itself an audited event.

Each level sets the Durable Agents approval mode for the agent's state-changing tools. Read-only tools run without approval at every level.

| Level | Approval mode | What the approvals inbox shows |
| --- | --- | --- |
| 1 Suggest | Propose only | The proposed action; a human performs it |
| 2 Approve | Always ask | Every proposed action, to approve, edit or reject |
| 3 Limited | Ask above a limit | Only actions above the agent's limits |
| 4 Full | Never ask | Nothing; actions appear in the agent's recent decisions |

An agent waiting for approval is paused at that tool call. It resumes from there when the human decides, however long that takes.

## Extension points and contribution surface

The five most common contributions can be made in TypeScript or Python, from a template, with a test, without building the Java core. This is a release requirement, not a goal.

| Contribution | Language | Contract | Template includes |
| --- | --- | --- | --- |
| New virtual agent | JSON graph spec + TypeScript or Python tools | Graph spec schema, tool SDK | Sample agent, recorded scenarios, eval test |
| New tool or integration (payment, carrier, ERP, LLM provider) | TypeScript or Python | gRPC tool service, or an MCP server | Stub service, contract test |
| Robot behaviour or simulation scenario | Python (ROS 2) or scenario files | ROS 2 messages, scenario schema | Sample behaviour, scenario runner |
| UI screen or storefront feature | TypeScript (React) | Public HTTP and event APIs | Page scaffold, API client |
| Eval scenario | YAML or JSON | Scenario schema | Example scenario, expected outcomes |

**Stable contracts**

- **Graph spec:** JSON schema for workflows, versioned
- **Tool SDK:** TypeScript and Python libraries for writing a tool as a gRPC service. The gRPC service definition comes from Durable Agents; a tool declares whether it changes state and whether it is idempotent, and receives an idempotency key with every call.
- **MCP server:** the store's functions published as MCP tools, with permission scopes
- **Domain events:** Kafka topics with versioned schemas
- **Robot interface:** ROS 2 topics and actions for tasks and telemetry

Changes to a published contract follow semantic versioning, with one release of overlap before removal.

## Audit, replay, observability and evals

The event journal is the audit trail. Every change to business state, and every agent and robot decision behind it, can be traced back to an event, an actor and a time.

**Audit**

- Each event records: actor (human, agent with version, robot, external agent), action, result, time, workflow instance. Inputs are recorded as ids and values that hold no personal data.
- For LLM steps also: model, prompt template version, token count, cost, and a link to the prompt, response and structured output in the payload store
- After a customer's data is erased, their events still show who or what acted, when, and at what cost. The text of the prompts and responses is gone.
- The journal is append-only. Corrections are new events, never edits.

**Replay**

- Rebuild any entity's state at any past point by replaying its events
- Replay a recorded session or workflow against a new agent version or model and compare it step by step with the recording. Replay calls no tools and stops where the new run diverges; it is a quick first check before evals.
- Show any order's full history in the ops console

**Observability**

- OpenTelemetry traces across HTTP calls, actors, workflow steps, LLM calls and robot tasks
- Metrics: throughput, step latency, LLM cost per agent and per workflow, robot utilisation, approval wait time
- Dashboards in Grafana; logs in Loki; traces in Tempo

**Evals**

- Scenario files define inputs (customers, orders, faults) and expected outcomes
- The scenario runner starts a fresh simulated store for each scenario and lets agents act in it for real, through their tools, so a new model can take a different route and still be scored on the outcome. The runner is part of the kit; it starts agents on a named model and prompt version through the Durable Agents eval hooks.
- Evals run in CI on every change to an agent, prompt or workflow
- A change that lowers an eval score below its threshold fails the build

## Non-functional requirements

The targets below are proposed starting points, to be confirmed by the first load tests.

| Area | Requirement | Proposed target |
| --- | --- | --- |
| Durability | No finished workflow step or business event is lost when a node is killed | Zero lost events in the kill-a-node scenario |
| Exactly-once effects | A payment, refund, stock move or purchase order happens once, even after retries and recovery. Every domain command carries the Durable Agents idempotency key, and the entity that receives it ignores a key it has already handled. The simulated payment provider, carrier and supplier do the same. | Zero duplicates in recovery scenarios |
| Recovery | Workflows on a failed node resume on another node | Within 30 seconds of the failure |
| Scale (fleet sim) | Many robots and agents run at once on a cluster | 10,000 simulated robots on a 3-node cluster |
| Laptop mode | The full kit runs on one machine with local models | 16 GB RAM, no paid API keys |
| Cost control | LLM spend is capped per agent and per day | Stops at the budget. Until the library limits each call's reply to what the budget has left, the last call can go over it by up to one reply. |
| Security | Every human, agent and external agent has its own identity and scoped permissions | No shared credentials; secrets never in events or logs |
| Privacy | Customer personal data can be removed on request | Personal data kept outside the events, referenced by id; prompt, response and tool text kept in the payload store and deleted on request |
| Portability | Runs on any Kubernetes and on Docker Compose | No cloud-specific service required |
| Licence | All code and required dependencies are open source | Apache 2.0 for the kit |

## Architecture summary (Option B: Java + Pekko core)

The core is one Java application running as an Apache Pekko cluster. It holds every domain entity, the workflow engine and the fleet simulation. Everything a typical contributor builds sits outside it, in TypeScript or Python.

&#91;embedded content: architecture · 4 layers\]

The core talks to the edge only through the published contracts in the extension points section, so an edge service can be rewritten in any language without touching the core.

**Why this split**

- Durability, sharding and recovery come from Pekko, so they are built in, not added on.
- Java is readable by the largest pool of JVM developers and is familiar to enterprise architects.
- TypeScript and Python at the edge give contributors the languages they already use for agents and integrations.

Component versions, libraries and deployment details belong in the separate tech-stack document.

## Demo scenarios and acceptance

The first release is done when each scenario below runs from one command and passes its check. The milestones section says in which order they arrive.

| # | Scenario | What happens | Passes when |
| --- | --- | --- | --- |
| 1 | Normal day | Synthetic customers place orders; agents and robots fulfil them | Every order ships or is correctly cancelled; ledger reconciles |
| 2 | Kill a node | One cluster node is stopped mid-workflow | All workflows resume; no lost or duplicate payments, stock moves or shipments |
| 3 | Robot failure | A robot stops mid-pick | Task is reassigned; stock count stays correct |
| 4 | Supplier delay | A supplier misses a delivery date | Replenishment agent finds an alternative or escalates; affected customers are told |
| 5 | Refund above limit | A customer asks for a large refund | Agent raises an approval; nothing is paid until a human approves |
| 6 | External agent | An outside agent orders and tracks stock through MCP | It succeeds within its permissions and is refused outside them |
| 7 | Model swap | A different LLM replaces the current one for one agent | Replay shows where the new model's decisions differ from recorded runs; eval scores for both models are shown side by side; the swap is blocked if scores drop below threshold |
| 8 | Audit an order | A reviewer opens one delivered order | Every step shows who or what acted, why, and at what cost |

## Milestones

The first release is built in three milestones. Each one runs end to end from one command and adds demo scenarios to the ones before it. The site edge node follows as phase 2.

| | Milestone 1: first slice | Milestone 2: full store | Milestone 3: open to contributors |
| --- | --- | --- | --- |
| Domains | Catalogue, Ordering, Inventory, Fulfilment, Customer service, each with only what the two flows need | Procurement and Finance; the first five completed | No new domains |
| Virtual agents | Shopping assistant, customer service agent | Replenishment agent, fulfilment planner, merchandising agent, finance agent | Agent template for contributors |
| Flows | Order to delivery; returns and refunds | Replenishment; daily close | Any flow drawn in the builder |
| Warehouse | Fleet-level simulation (2D grid) | Fleet simulation at the scale target | Physical-level simulation (ROS 2, Gazebo, Open-RMF) |
| Screens | Storefront, approvals inbox, order timeline; the Durable Agents dev viewer | Overview, agents, warehouse map, policies | Workflow builder |
| Contracts | None published yet | Graph spec | Tool SDK, MCP server, domain events, robot interface; contribution templates |
| Evals | Scenario runner, with scenarios for the two agents | Scenarios for all six agents, run in CI | Eval scenario template |
| Runs on | One laptop, Docker Compose | Laptop and Kubernetes | Laptop and Kubernetes |
| Demo scenarios | 2 Kill a node, 3 Robot failure, 5 Refund above limit, 7 Model swap, 8 Audit an order | 1 Normal day, 4 Supplier delay | 6 External agent |
| Durable Agents | Version 1 | Version 1.1 | Version 1.2 |

**Why this order**

- Milestone 1 uses every core part of Durable Agents in a small store, so the library's API is settled before four more agents and two more domains are built on it.
- Milestone 2 completes the business. "Normal day" needs Finance to reconcile the ledger, and "supplier delay" needs Procurement, so both land here.
- Milestone 3 publishes the contracts. They are frozen only after two milestones of use, because a published contract is costly to change.

**Phase 2: site edge node.** Starts after milestone 3 and is specified in its own document. Until then the core's fleet simulation plays the edge's role.

## Out of scope and open questions

**Out of scope for the first release**

- Physical robots (the ROS 2 interface keeps the door open)
- Real payment providers, carriers and suppliers (simulated)
- Multiple warehouses, currencies or tax regimes
- Marketing, advertising and loyalty programmes
- Multi-tenant hosting

**Open questions**

- [ ] Does "real test" mean physical robots in a later release, or a real-world pilot of the software with simulated robots?
- [ ] Event journal on Postgres only, or Postgres for laptop mode and Cassandra as an option for large clusters?
- [ ] Kafka or Redpanda as the default for laptop mode?
- [ ] Which local model is the default for laptop mode?
- [ ] Project name and licence confirmation (Apache 2.0 proposed)
- [ ] Which demo scenario ships first as the headline?
