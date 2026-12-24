# Participants: implementation plan

Status: built, 2026-12-15. All four phases are in `durable-agents-core`, with tests in DirectoryTest, TaskNodeTest, TriggerTest, RobotTest and SerializationTest, and the example uses each part. Differences from this plan:

- No `PersonEntity`. `TaskEntity` (one per task) holds the offer, acceptance and delegate; presence and workload live in Distributed Data (`PresenceStore`); registrations live in `DirectoryEntity`.
- Workload counts are approximate after a full cluster restart, because Distributed Data is not durable here.
- A robot with a task is busy. When every robot with the capability is busy, the task goes to the capability's role inbox instead of waiting for a free robot.
- Robot task progress is not journaled.
- A session started by a trigger shows its trigger only in the turn id.
- Inbox lists lag one message behind a task opening or closing.
- `AssignmentPolicy` has `AS_DECLARED`, `NO_AGENTS` and `PEOPLE_ONLY`. `PEOPLE_ONLY` also keeps robots out.

This plan builds the Participants section of the library spec ([Durable Agents for Apache Pekko functional spec.md](Durable%20Agents%20for%20Apache%20Pekko%20functional%20spec.md)). The reasoning behind it is in [abstract-agents.md](abstract-agents.md). It is written against the code in `durable-agents/` as it stands on 2026-12-15.

## Decisions to confirm before starting

The spec leaves these open. The plan assumes the recommendation in each row; a different answer changes the phase named.

| Question | Recommendation | Affects |
| --- | --- | --- |
| Umbrella term | "Participant", as in the spec | All phases |
| Does the task node replace the human task and external task nodes? | No. Add `task` beside them. Old specs keep working. `human` can later become shorthand for a `task` node assigned to a role. | Phase 1 |
| Where person data comes from | A `PersonDirectory` interface the application implements. The library ships a static implementation for tests and the example. | Phase 1 |
| Where robot entities live | In the core cluster first, because the edge node does not exist yet. Phase 3 keeps the edge sync contract in mind but does not build it. | Phase 3 |
| Which version adds participants | Decide with the kit's milestones. This plan uses phases, not versions. | Release plan |

## Starting point in the code

| Today | Where | What changes |
| --- | --- | --- |
| One inbox entity holds every open task (`ENTITY_ID = "all"`) | `inbox/TaskInboxEntity.java` | Split into one inbox per role and one per person (phase 0) |
| Human tasks go to a role; escalation moves them to another role | `HumanTask.role`, `WorkflowEntity` (`StepTimedOut`, `HumanTaskEscalated`) | Tasks can go to a person, chosen by capability (phase 1) |
| Agents run only when called | `Agents.ask`, `Services.startTurn` | Event and schedule triggers start them (phase 2) |
| Domain events reach only steps already waiting for them | `Workflows.publishEvent` → `EventWaitEntity` | Events can also start workflows and sessions (phase 2) |
| Robots are reached through an external task handler | `ExternalTaskHandler`, `ExternalTask` | A robot entity per machine, reached through a fleet connector (phase 3) |
| A decision records who made it | `Decision.decidedBy` | Checked against the task's assignee or their delegate (phase 1) |
| Starting a workflow twice with the same instance id does nothing the second time | `WorkflowEntity.onStart` ("already started") | Triggers rely on this to avoid duplicate starts (phase 2) |

## Rules for every phase

These come from the durability rules and the generics note in the proposal.

- Record, then act. An assignment, an offer or a command to a robot is persisted before it is sent. On recovery the same one is sent again, under the same task id.
- Every new command, event and state type implements `JsonSerializable` and is a concrete class. Application payloads (robot reports, robot state, person details) are kept as JSON and converted with the class the application registers.
- No personal data in events. Events hold participant ids. Names and contact details come from `PersonDirectory` when a screen or a task needs them.
- Telemetry and presence changes are not journaled. The journal holds what a person or a robot decided or did.
- Each phase ends with its tests passing, the example updated, the dev viewer showing the new parts, and the spec, README and proposal updated.

## Phase 0: groundwork

**Goal.** The shared participant model, a directory, and an inbox that does not funnel every task through one entity.

**Build**

1. Package `com.provenmap.durableagents.participant` with:
   - `ParticipantId(Kind kind, String id)`, written as `person:p-381`, `robot:R-12`, `agent:returns-classifier`
   - `Kind` (`AGENT`, `ROBOT`, `PERSON`)
   - `Capability(String name, JsonNode limits)`, for example `approve-refund` with `{"maxAmount": 500}`
   - `Presence(State state, Instant since, Instant lastSeen)`, where `State` is available, busy, away or offline
2. `DirectoryEntity`: one sharded entity per kind, holding each participant's registration (capabilities, location, active or retired). Registrations are event-sourced.
3. Presence and current workload are kept in Pekko Distributed Data (an `LWWMap` keyed by participant id), not in the journal, because they change often and are rebuilt from the participants themselves after a restart.
4. Split `TaskInboxEntity`: entity id `role|<role>` or `person|<id>`. `Services.openTask`, `closeTask` and `escalateTask` route by the task's target. `Tasks.pending(role)` keeps its signature. `Tasks.pendingFor(ParticipantId)` is new.
5. A `Directory` API on `DurableAgents`: `register`, `retire`, `find(capability, kinds)`, `presence(id)`.

There is no migration for existing inbox journals: the only ones are in development databases, which the example recreates on every run.

**Tests**

- Tasks for different roles land in different inbox entities. `pending(role)` returns the same results as before the split.
- Register, update and retire a participant. Find by capability and kind.
- Presence survives the loss of one node in a three-node test cluster, and is never written to the journal.

**Done when** all existing tests pass unchanged, the new tests pass, and the example runs as before.

## Phase 1: people and the task node

**Goal.** A workflow assigns a task by capability to a person or an AI agent. Which kinds may take it is a policy, read at the time of assignment.

**Build**

1. **`PersonEntity`**, sharded by person id.
   - State: capabilities, availability (on shift, away, out of office, with a delegate and an end time), open task ids.
   - Commands: `SetAvailability`, `Offer`, `Accept`, `Decline`, `Delegate`, `Close`.
   - Events: `AvailabilityChanged`, `TaskOffered`, `TaskAccepted`, `TaskDeclined`, `TaskDelegated`, `TaskClosed`.
   - `Offer` is idempotent by task id, as `TaskInboxEntity.Open` is today.
2. **`PersonDirectory` interface:** `find(personId)`, `withCapability(name)`, `availability(personId)`. The library ships `StaticPersonDirectory`, which reads people from a list or from config.
3. **Task node.**
   - `NodeSpec` gets `assignTo`: a record `AssignTo(String capability, List<String> kinds, String when)`, where `when` is an optional expression over the task input (for example `input.amount <= 500`). `escalateTo` also accepts a capability.
   - `graph-spec.schema.json` and `SpecValidator` check the new fields. Capabilities are registered at runtime, so the validator checks that one is given, not that it exists.
4. **Assignment.**
   - An `Assigner` in `Services` filters the directory by capability, kind, presence and the capability's limits, then picks the least loaded participant, breaking ties by id so the choice is repeatable.
   - `WorkflowEntity` persists `TaskAssigned(stepKey, participantId, reason)` before offering. On recovery it offers the same participant again.
   - A decline or a person going away moves the task to the next candidate. Candidates who declined are kept in the step's token, so the task never returns to them.
   - A timeout escalates to `escalateTo`, as human tasks do today.
5. **AI agents as assignees.**
   - `AgentDefinition.builder(...).capability("approve-refund")` registers the agent in the directory at startup.
   - When an agent is chosen, the step runs as an agent step through `Services.startTurn`, and its output becomes the step's output.
6. **`AssignmentPolicy` interface,** like `ApprovalPolicy`: `allowedKinds(workflowId, nodeId, input)`. This is how the commerce kit's autonomy levels are expressed. Changing the policy moves a step between people and agents without changing the spec.
7. **`Tasks` API:** `accept`, `decline`, `delegate`. `decide` rejects a decision whose `decidedBy` is not the assignee or their delegate.
8. **Dev viewer:**
   - A Participants tab listing people with presence, open tasks and capabilities.
   - Task nodes in the workflow graph show who holds them.
   - Assignment events appear in the activity strip.
9. **Example:**
   - The returns desk's `review` node becomes a `task` node assigned to `approve-refund`.
   - Three demo people with different limits and shifts, held in `StaticPersonDirectory`.
   - The built-in reviewer acts as those people.
   - A `--autonomy` option lets the classifier agent take reviews up to an amount.

**Tests**

- Assignment picks the same person for the same directory state.
- A crash after `TaskAssigned` re-offers the task to the same person, and the task appears once in their inbox.
- A decline moves the task to the next candidate and never back. An away person is skipped. A delegate receives the task and can decide it.
- A timeout escalates to the `escalateTo` capability.
- A decision by someone other than the assignee or their delegate is refused.
- Under a policy that allows agents, the step runs as an agent step. Changing the policy alone moves the next instance's step back to a person.
- No person's name or contact detail appears in the journal: scan every event written by the tests.
- The validator accepts and refuses task nodes correctly. Specs with `human` nodes run unchanged.

**Done when** the tests pass, the example's review step goes to named people, and switching `--autonomy` moves small reviews to the agent with no spec change.

## Phase 2: triggers

**Goal.** Events and schedules start sessions and workflows, once each, even when the same event is published twice.

**Build**

1. **Trigger definitions in the builder:**
   - `Trigger.onEvent("parcel-received").startWorkflow("return-request").instanceId(expr).input(expr)`
   - `Trigger.onEvent(...).startSession("returns-assistant")`
   - `Trigger.every(Duration)` or `Trigger.cron(...)`, with the same start options

   Triggers are defined in code and registered on every node, as agents are.
2. **Event triggers.**
   - `Workflows.publishEvent` delivers to waiting steps as today, then evaluates each trigger for that event type.
   - The instance id comes from an expression over the event, so publishing the same event again hits "already started" and starts nothing new.
   - `StartOptions` gets `startedBy`, recorded in the workflow's start event as `trigger:<name>`.
3. **Schedule triggers.**
   - `ScheduleEntity`: one sharded entity per schedule trigger. It persists the last time it fired and runs the next firing on a Pekko timer.
   - The instance id is `<trigger>|<scheduled time>`, so a restart cannot fire the same run twice.
   - A missed-run policy decides what happens to runs missed while the cluster was down: skip them, or run one to catch up.
4. **Events from outside.** An `EventSource` interface for feeding events from a durable source. Callers that retry `publishEvent` are already safe, because starts are idempotent. A Pekko Projections adapter for the application's own journal is optional in this phase.
5. **Dev viewer:** "started by" on workflows and sessions. Schedule triggers with their next run.
6. **Example:** a nightly-style schedule (every 2 minutes in the demo) starts a stock check workflow. A `return-requested` event starts the return workflow, replacing part of the built-in traffic.

**Tests**

- An event starts a workflow. The same event published twice starts one instance.
- An event trigger starts an agent session with the event as input.
- A schedule fires on time. A restart does not fire the same run again. Both missed-run policies behave as described.
- `startedBy` is recorded and survives recovery.

**Done when** the tests pass and the example's return workflows start from events.

## Phase 3: robots

**Goal.** Each robot has an entity that shows its last reported state, takes tasks by capability, and never records work the robot has not confirmed.

**Build**

1. **Application interfaces**, as sketched in the proposal:
   - `RobotType<S, R>`: name, state and report classes, initial state, how a report updates the state, which reports are task updates, and whether the robot can take a task.
   - `FleetConnector<R>`: send a task (carrying its idempotency key), subscribe to reports.
2. **`RobotEntity`**, sharded by robot id.
   - Journaled: task accepted, progress, done, failed, fault, online, offline.
   - Current state `S` is updated from reports in memory and saved only in snapshots. After a restart the entity shows the last saved state as stale until the next report arrives.
   - Reports and state are stored as JSON and converted with the classes from `RobotType`.
3. **Commands.** `AssignTask`, `CancelTask`, `Pause`. Commands for an offline robot are queued and sent when it reconnects, or expire after a set time and fail the task.
4. **Task node with robots.**
   - `kinds: ["robot"]` lets the `Assigner` choose a robot by capability, presence and `RobotType.canTake`.
   - The robot entity sends the task through the fleet connector. Its task updates finish or fail the workflow step.
   - A fault fails the step with `ROBOT_FAULT`. The node's retry policy then assigns another robot, and the faulted robot's task is cancelled first, so the work is not done twice.
5. **External tasks stay** for systems that are not participants.
6. **`SimulatedFleet`:** a fleet connector for tests and the example. Its robots move, report, go offline, come back and fault on request.
7. **Dev viewer:** robots in the Participants tab with presence, current task and the age of their last report. In demo mode, a "fault robot" button.
8. **Example:** a warehouse step in the return flow (put the returned item back on the shelf) runs on simulated robots.

**Tests**

- A task is recorded as done only after the robot reports done.
- A command for an offline robot is queued and sent on reconnect, or expires and fails the step.
- A fault mid-task reassigns the task to another robot, the first robot's task is cancelled, and the work is recorded done once (the kit's robot failure scenario).
- A thousand position reports produce no journal events.
- After a restart, the last saved state is shown as stale until the next report.
- Duplicate task updates after a reconnect are ignored.

**Done when** the tests pass and the example shows a robot fault followed by reassignment in the dev viewer.

**Not in this phase:** robot entities owned by the site edge node and mirrored to the core. The edge node spec needs to settle ownership and sync first.

## Across phases

- **Identity.** `ToolInvocation`'s caller becomes a `ParticipantId`, so tools can check the caller's scopes and the audit trail names the participant that acted. Phase 1 adds it for people and agents; phase 3 for robots.
- **Telemetry.** Spans for assignment and robot commands. Metrics for open tasks per participant and for presence.
- **Spec updates.** Phase 1 adds the task node to the spec's node types table. Phase 2 adds triggers. Each phase updates the release plan once its version is decided.

## Order and size

| Phase | Depends on | Relative size |
| --- | --- | --- |
| 0. Groundwork | Nothing | Small |
| 1. People and the task node | Phase 0 | Large: the task node touches the workflow engine, validator, schema, viewer and example |
| 2. Triggers | Phase 0. Can run beside phase 1. | Medium |
| 3. Robots | Phases 0 and 1 | Large |

Phases 1 and 2 can be built in parallel once phase 0 is done.
