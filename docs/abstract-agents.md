# Participants: AI agents, robots and people

Status: built, 2026-12-15; see the status line of [participants-implementation-plan.md](participants-implementation-plan.md) for where the build differs. Implementation plan: [participants-implementation-plan.md](participants-implementation-plan.md).

This note proposes one model for the three kinds of worker the library deals with: AI agents, robots and people. It follows the structure of the original notes: the three kinds first, then the standards for the abstractions.

## Terms

The library spec uses "agent" for one LLM task. The commerce kit uses "virtual agent" for a workflow with agent steps. Adding robots and people as agents would give the word three meanings, so this note uses:

| Term | Meaning |
| --- | --- |
| Participant | Anything a workflow can give work to. Three kinds: AI agent, robot, person. |
| AI agent | Software only. An LLM task, or a workflow of LLM tasks (the kit's virtual agent). |
| Robot | A physical machine with one entity in the cluster that stands for it. |
| Person | A human with one entity that stands for them, for human-in-the-loop work. |

"Agent" on its own keeps its meaning in the spec: one LLM task.

## What exists today

| Kind | Built | Missing |
| --- | --- | --- |
| AI agent | Agent sessions; workflows with agent steps | Starting from events. An agent runs only when called (`ask`). A workflow's event wait works only inside an instance that is already running. |
| Robot | The workflow's external task node (the example's carrier uses it) | An entity for each robot. Today a robot is only a handler that receives tasks. |
| Person | The task inbox, routed to roles | An entity for each person: their own inbox, availability, delegation and workload. |

## 1. The three kinds

### 1.1 AI agents

An AI agent can carry out a business function: watch a set of events, call tools and make decisions. Most of this exists. What is missing is **triggers**:

- **Event trigger:** start a session or a workflow when a domain event arrives, with the event as input. The trigger's correlation key decides whether the event starts a new instance or goes to a running one.
- **Schedule trigger:** start one on a schedule, such as a nightly replenishment check.

A trigger is recorded like any other start, so replay and the activity feed see it.

### 1.2 Robots

Each robot has one entity, keyed by robot id, paired one to one with the machine. Reading the entity shows the robot's state, and commands to the robot go through it.

Rules:

- **The entity is not the robot.** Its state is "last reported at time T". It never records that the robot did something until the robot confirms it.
- **Presence.** Online, busy, offline, with the last-seen time. A workflow can see that a robot is offline before it assigns a task.
- **Commands go through the entity, never around it.** Each command carries an idempotency key and follows the same approval rules as a tool. Commands for an offline robot are queued and either sent when it reconnects or expire.
- **Raw telemetry stays out of the journal.** Position and battery level are kept as current state. The journal holds only meaningful events: task accepted, progress, done, failed, fault, came online, went offline.
- **Motion control and safety stay on the robot and the edge node.** The entity sends tasks, never motor commands. Hard limits such as an emergency stop or a geofence are enforced at the edge, whatever an agent or workflow asks for, as the edge node spec requires.

Open: whether the robot entity lives in the core cluster, on the site edge node, or on both with sync. The edge node spec's fleet layer already assigns robots, so the two specs must agree.

### 1.3 People

Each person has one entity that represents them. It is a representation, not a proxy: it offers tasks and records decisions, and never acts for the person.

It holds:

- Their own inbox, alongside the role inboxes that exist today
- Capabilities, such as "approve-refund up to 500"
- Availability: on shift, away, out of office, with a delegate
- Current workload, so tasks can be spread across people

Rule 7 applies: events refer to the person by id. Names and contact details stay outside the journal and can be erased.

This is the most useful of the three right now. The kit's approvals, escalations and autonomy levels need tasks assigned to a named person, not only to a role.

### What the three share

All three kinds take work the same way:

1. A workflow offers a task.
2. The participant accepts it, queues it or refuses it.
3. It reports progress.
4. It finishes or fails.

Each participant also has capabilities and a presence. With that in common, a workflow node can say "assign to whoever can approve refunds" in place of naming a role or a robot. A step can then move from a person to an AI agent, or from an AI agent to a person, by changing a policy and not the workflow graph. That is how the kit's autonomy levels should work.

The kinds differ in ways the contract must keep visible:

| | AI agent | Robot | Person |
| --- | --- | --- | --- |
| Typical time to finish | Seconds | Minutes | Hours to days |
| Can be offline | No | Often | Yes (shifts, leave) |
| Safe to retry a task | When its tools are idempotent | Only with an idempotency key the robot honours | No: ask again, never repeat |
| Replay | Re-run against a new model | Recorded result only | Recorded result only |

Timeouts, acknowledgements and retry rules are therefore set per kind, not hidden behind one interface.

Sketch of a workflow node that assigns by capability (not built; the field names are illustrative):

```json
{
  "id": "review",
  "type": "task",
  "title": "Approve the refund",
  "assignTo": { "capability": "approve-refund", "kinds": ["person", "agent"] },
  "timeout": "PT2H",
  "escalateTo": { "capability": "returns-lead" },
  "next": "approved"
}
```

## 2. Standards

### 2.1 Abstractions

The library runs the entity. The user supplies small, typed parts. Users should not extend Pekko behaviours or abstract actor classes, for two reasons:

- A base class that users extend exposes Pekko internals and freezes the protocol. Any change in the library then breaks user code.
- The durability rules (record before acting, never re-ask on recovery) can be enforced only if the library owns the entity.

**Generics.** Generic types are fine on interfaces and abstract classes when each concrete class fills them in. A type parameter left open, such as an application's report inside a library event, comes back from the journal as a plain map, so the library keeps such payloads as JSON and converts them with the class the application registers.

This matches how agents are defined today: `AgentDefinition.builder(...).outputType(Classification.class)` is typed where users touch it and declarative elsewhere.

The abstractions come in two levels.

**Level 1: what every participant offers.** The library implements it for each kind; users call it.

```java
public interface Participant {
    String id();                                  // "robot:R-12", "person:p-381", "agent:returns-classifier"
    Kind kind();                                  // AGENT, ROBOT, PERSON
    Set<String> capabilities();                   // "approve-refund", "pick", "classify-return"
    Presence presence();                          // available, busy, away or offline, with the last-seen time
    CompletionStage<Assignment> assign(Task task);  // accepted, queued or refused; never "done"
}
```

**Level 2: what users write for a kind.** For example, one robot model and the fleet system it is reached through:

```java
public interface RobotType<S, R> {
    String name();                                // "amr-picker-v2"
    Class<S> stateType();
    Class<R> reportType();
    S initial(String robotId);
    S onReport(S state, R report);                // updates current state; not journaled
    Optional<TaskUpdate> taskUpdate(R report);    // accepted, progress, done, failed, fault: journaled
    boolean canTake(S state, Task task);          // battery, payload, zone
}

public interface FleetConnector<R> {
    CompletionStage<Void> send(String robotId, Task task);   // the task carries its idempotency key
    void subscribe(BiConsumer<String, R> onReport);           // reports from the fleet system or edge node
}
```

People get the same treatment: a `PersonDirectory` interface reads capabilities and availability from the company's own systems (HR, calendar, identity provider), and the library keeps the person's inbox and decisions.

Registration stays in the builder:

```java
DurableAgents.builder(system)
        .robotType(new PickerRobot(), new VendorFleetConnector(fleetUrl))
        .personDirectory(new CompanyDirectory(...))
        .start();
```

All of these are sketches for discussion. None of these types exist yet.

### 2.2 Defined in code, or added at runtime

Two different things are meant by "added dynamically":

- **A new instance of a known kind.** For example, a new robot of an existing model, or a new person. This is cheap: sharding creates the entity on its first message. What is needed is a **directory entity** that lists participants and finds them by capability, location or presence. Sharding cannot list its entities cheaply.
- **A new kind.** For example, a robot model nobody wrote code for. This needs the kind's definition stored as data, versioned and validated before use, as graph specs already are. Build it only when a real case needs it. Kinds defined in code and registered at startup on every node cover most cases.

So: kinds are defined in code (for example, the order management agent, a robot model); instances are added at runtime through the directory.

### 2.3 Other things to settle

- **Identity and scopes.** Every participant has an identity. A robot or an agent calls tools with its own identity and scopes, and the audit trail shows which participant acted.
- **How participants talk to each other.** Through recorded tasks and events, not free-form chat between agents. Free-form chat is hard to replay and hard to audit, and the spec keeps agent-to-agent messaging (A2A) out of scope.
- **Replay.** Robots and people cannot be re-run. Replay feeds back their recorded results, as rule 6 already does for tools.
- **Lifecycle.** Registering, retiring and versioning participants while tasks are in flight. A retired robot's open tasks are reassigned, never dropped.
- **Reconnecting after time offline.** A robot or an edge node that was offline sends what happened meanwhile. The entity must merge it without recording a task twice. The edge node spec's sync rules apply.

## Suggested order

1. **People and assignment by capability.** Smallest, and needed by the kit's first milestone (approvals and escalation).
2. **Event and schedule triggers** for AI agents.
3. **Robots**, built with the edge node work and tested against the kit's fleet simulation. Not before there is something real to test against.

## Changes to the existing specs if this is accepted

- Library spec: the "Participants" section was added on 2026-12-15, with a Building blocks row and four open questions. Still to do: add the task node and triggers to the node types table, and place the three items above in the release plan.
- Kit spec: describe autonomy levels as assignment policies over participants.
- Edge node spec: decide where robot entities live and how they sync.

## Open questions

- [ ] Umbrella term: "participant", or another word?
- [ ] Where robot entities live: core, edge or both
- [ ] Does the new task node replace the human task and external task nodes, or sit beside them?
- [ ] Where person data comes from: the application's own tables, or an identity provider through `PersonDirectory`
