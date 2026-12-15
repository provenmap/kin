# Site edge node: functional spec

Dec 10, 2026 · @Murali Krishna Ganta

The site edge node runs each warehouse's robots on site. It makes routine decisions with a local model, keeps working when the link to the server is down, and syncs its full history when the link returns. It is an optional module, planned for phase 2, and the store runs end to end without it.

## Purpose and scope

**Goal.** Show that an AI-native business can push decisions to where the work happens, without losing control or the audit trail. The edge node is to the warehouse what the core runtime is to the business: the place where state lives and decisions are recorded.

**In scope**

- Running robot tasks on site, through ROS 2
- Local decisions by a small local model, within limits set by the server
- Deterministic safety rules that no model can override
- A local event journal and a sync protocol with the core
- Full operation for a bounded time with no network
- Remote updates of models, workflows and policies, with rollback

**Assumptions**

- One edge node per warehouse site; the core may manage many sites.
- The edge node uses the same runtime as the core (Java on Apache Pekko) and runs its workflows and local agents on the shared Durable Agents library, so events, workflows and tooling are the same on both sides.
- Robots are simulated in the first version (Gazebo and Open-RMF). The design does not depend on simulation.
- The local model runs on the edge node's own hardware, with no cloud call.

## Authority split

The edge node owns physical facts; the core owns business facts. Each side accepts the other's facts as given, so a sync never has to merge two versions of the same thing.

| Fact | Owner | Example events |
| --- | --- | --- |
| What was picked, packed or put away | Edge | ItemPicked, OrderPacked, GoodsPutAway |
| Where stock physically is, and what is damaged | Edge | StockFoundAt, ItemDamaged, CountCompleted |
| Robot state, faults and positions | Edge | RobotFaulted, RobotCharged |
| Local decisions and their reasons | Edge | TaskResequenced, TaskReassigned |
| Orders, cancellations and priorities | Core | OrderPlaced, OrderCancelled, PriorityChanged |
| Prices, payments, refunds, purchase orders | Core | PaymentCaptured, RefundIssued, PurchaseOrderRaised |
| Customer promises (delivery dates) | Core | PromiseUpdated |
| Policies, limits, model and workflow versions | Core | PolicyPublished, EdgeReleasePublished |

**When the two collide.** If the core cancels an order while the edge is offline and the edge has already packed it, both facts stand. On sync, the core starts a compensation step: unpack and return to stock. Nothing is overwritten.

## Components

The edge node is a small copy of the core's runtime, plus the parts only a site needs: a local model, fleet management and a safety controller.

&#91;embedded content: edge node components · 9 parts\]

The local model and the workflow engine propose work; the safety controller sits between them and the robots and refuses anything outside the rules.

## Local decision making

The local model decides how the site does its work, never what the business promises. Every local decision is recorded with its inputs, the model version and its reason, and synced to the core like any other event.

| Decision | Who decides | Notes |
| --- | --- | --- |
| Re-order picks when an aisle is blocked | Local model | Within the current shift plan |
| Move a task to another robot after a fault | Local model | Same task, same order |
| Pick the same SKU from another bin | Local model | Only bins already recorded for that SKU |
| Decide when robots charge | Local model | Within battery limits set by policy |
| Flag an item as damaged from camera images | Local model | Flag only; the item is held, not written off |
| Summarise a fault for the supervisor | Local model | Text for humans; no action taken |
| Substitute a different product | Core | Changes what the customer receives |
| Split, delay or cancel an order | Core | Changes a customer promise |
| Write off stock, raise a purchase order | Core | Changes money or supplier commitments |
| Anything in the safety rules | Deterministic controller | Never a model |

**While offline,** decisions that need the core wait in a queue. Work that depends on them pauses, and the site carries on with other tasks.

**Limits** for each local decision type (for example, how many tasks may be moved per hour) come from the core as policy and are enforced on the edge. Above a limit, the decision goes to the on-site supervisor.

## Safety rules

Safety is enforced by a deterministic controller below the decision layer. A model can ask a robot to do something; the controller decides whether it may.

- **Emergency stop:** a physical or console stop halts all robots in the zone at once, whatever any workflow or model is doing.
- **Collision avoidance and speed limits:** handled by the robot's navigation stack and the fleet traffic layer, never by the model.
- **Zones:** areas can be closed to robots (people working, spill, maintenance). Tasks into a closed zone are refused.
- **Loads:** a robot refuses a task above its rated load or with an unbalanced load report.
- **Battery floor:** below a set charge level, a robot finishes its current move and goes to charge; no new tasks.
- **Unknown state:** if a robot's position or state is uncertain, it stops and waits for a human.
- **Model failure:** if the local model is down or returns an invalid decision, the node falls back to a fixed rule-based plan. Work slows; it does not become unsafe.

Every safety stop and refusal is recorded as an event. Safety rules are versioned and changed only by a signed release, not by policy settings in the console.

## Offline operation and sync

The edge node treats a lost link as a normal operating mode, not an error. Because both sides keep event journals, sync means sending events across, not merging database rows.

&#91;embedded content: online, offline, reconnect · 3 modes\]

**Sync rules**

- Every event has a globally unique id and a per-site sequence number. The receiver applies an event once and ignores repeats.
- Events are sent in sequence order. A gap holds back later events until it is filled.
- Each side only accepts facts it does not own (see the authority split). It never edits the other side's events.
- A clash, such as a packed order that was cancelled, becomes a new task, never an overwrite.
- If the site stays offline beyond the supported period, it finishes in-progress tasks, starts no new customer orders, and alerts the supervisor.

## Robot integration

Robots connect to the edge node over ROS 2. Each robot is also an event-sourced entity in the edge runtime, so its history survives restarts and syncs to the core.

**Robot interface**

- **Tasks:** ROS 2 actions for move, pick, place, put away, dock and charge, each with progress feedback and a result
- **Telemetry:** ROS 2 topics for position, battery, load, faults
- **Fleet coordination:** Open-RMF for task allocation across robots and traffic between them
- **Robot types:** a robot type declares what tasks it supports and its limits (load, speed, reach). New types are added as adapters, without changing the edge runtime.

**Task lifecycle**

1. A workflow step creates a robot task as an event.
2. The fleet layer assigns it; the assignment is recorded.
3. The robot reports progress; each milestone is recorded.
4. The robot reports success or failure; the workflow continues or the task is reassigned.

A task is never marked done from a command alone. It is done only when the robot reports the physical result.

## Updates and remote management

The core manages every edge node remotely. An edge node never changes its own software, model or rules.

| What is updated | How | Rollback |
| --- | --- | --- |
| Local model | Signed release from the core, downloaded in the background, switched at a quiet moment | Previous model kept on disk; one command to switch back |
| Workflows | Graph specs published from the builder; running tasks keep their version | Previous version stays available |
| Policies and limits | Published from the ops console; take effect at once | Previous policy restored from history |
| Safety rules | Signed release only, with a site supervisor's approval to apply | Previous release kept |
| Edge runtime | Rolling restart; the local journal survives | Previous image kept |

**Health reporting.** Each node reports version, model in use, sync lag, queue length and robot status. The ops console shows every site on one screen.

**Evaluation before release.** A new local model or workflow passes two checks in CI before it can be released to any node. First it is replayed against recorded site decisions, which shows where it would have decided differently; replay sends no command to a robot. Then it runs the site's eval scenarios (blocked aisle, robot fault, low battery) in the site simulation and is scored on the outcome. A release that scores below its threshold is blocked. A release can go to one site first before all.

## Deployment and hardware targets

The edge node ships as containers and runs in three modes. Exact hardware sizes are to be set after the first model and load tests.

| Mode | Runs on | Purpose |
| --- | --- | --- |
| Developer | The same laptop as the core, in Docker Compose | Build and test edge features with simulated robots |
| Site simulation | A separate machine or VM per simulated site | Test offline behaviour and multi-site sync |
| Site hardware | An on-site server or GPU-equipped edge box | Run a real site's robots and local model |

**Requirements on the site hardware**

- Enough GPU or accelerator memory to run the chosen local model at the decision rate the site needs
- Local storage for the event journal for the longest supported offline period, plus model files for two versions
- Two network paths where possible (wired and cellular), though neither is required for safe operation
- A hardware emergency stop that works with the edge node switched off

## Non-functional requirements

The targets below are proposed starting points, to be confirmed by tests.

| Area | Requirement | Proposed target |
| --- | --- | --- |
| Offline operation | The site keeps working with no link to the core | At least one full shift (8 hours) |
| No data loss | Every event recorded on the edge reaches the core after reconnect | Zero lost events in network-cut scenarios |
| No duplicates | Events sent twice are applied once | Every event carries a unique id; the core ignores repeats |
| Sync time | Backlog from an offline shift is applied after reconnect | Within 5 minutes |
| Local decision latency | Time from a trigger (blocked aisle, fault) to a new plan | Under 2 seconds |
| Safety independence | Safety stops work with the model, runtime or network down | Always |
| Fallback | Site keeps working if the local model fails | Rule-based plan takes over within 10 seconds |
| Security | Node identity, signed releases, encrypted link to the core | No unsigned code, model or safety rule runs |

## Demo scenarios and acceptance

The edge node is done when each scenario runs from one command and passes its check.

| # | Scenario | What happens | Passes when |
| --- | --- | --- | --- |
| 1 | Cut the network mid-shift | The link to the core drops for a simulated shift | Robots keep working; after reconnect every event reaches the core once |
| 2 | Cancelled while offline | The core cancels an order the edge has already packed | Both facts are kept; a return-to-stock task runs after sync |
| 3 | Blocked aisle | An aisle closes during picking | The local model re-plans within the latency target; the reason is recorded |
| 4 | Model goes down | The local model process is stopped | The rule-based plan takes over; no unsafe action |
| 5 | Emergency stop | A zone stop is triggered during a model-planned task | All robots in the zone stop at once; the model's plan is ignored |
| 6 | Bad model release | A new local model scores below its threshold on the eval scenarios in CI | The release is blocked before reaching any site; the replay report shows which decisions changed |
| 7 | Two sites | Two simulated sites run under one core | Each syncs on its own; stock and orders stay correct per site |

## Out of scope and open questions

**Out of scope**

- Safety certification for real sites (the kit shows the pattern; certification belongs to whoever deploys it)
- Low-level robot control, motion planning and SLAM (left to ROS 2 and robot vendors)
- Sites sharing robots or stock directly with each other

**Open questions**

- [ ] Which local model, and on what minimum hardware?
- [ ] Local journal store: embedded Postgres, or a lighter embedded database?
- [ ] Longest offline period to support: one shift, one day, or longer?
- [ ] Does the edge node join the core's Pekko cluster, or stay a separate cluster linked by gRPC and events? (Separate is assumed, so a site survives the core being down.)
- [ ] Is physical robot testing planned, and if so, which robot?
