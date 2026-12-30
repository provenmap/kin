# Blood edge node: functional spec

Status: draft for review, 2026-12-29. Nothing in this spec is built except the baton rules named under [Starting point](#starting-point).

The Blood edge node is a small program that runs one warehouse site's robots. It takes jobs from the core (the Kin library), shares them among robots, keeps working when the link to the core is down, and sends its history back when the link returns. It is written in Blood.

This spec builds a first version of the [site edge node](Site%20edge%20node%20functional%20spec.md). That document still says what the edge node is for and who owns which facts. This one says how the Blood edge node delivers part of it, and lists [what changes](#changes-to-the-site-edge-node-spec) in it.

## Purpose and scope

**Goal.** Cut the link in the middle of a shift. Robots keep working, and after reconnecting every event reaches the core and takes effect once.

**In scope**

- Jobs, holds, expiry, cancellation and confirmation at one site
- A local journal that survives a crash or power cut
- A sync protocol between a site and the core
- Simulated robots, sensors, network, disk and clock, so any failure can be replayed
- A Java adapter that connects the edge node to the library

**Out of scope for now**

- A local model. Work is planned by fixed rules, which the edge node spec already requires as the fallback.
- Physical robots, ROS 2 and Open-RMF
- Signed releases and remote updates
- Business decisions. Orders, refunds and promises stay in the core.

**Not for real machines.** Blood is early pre-alpha, with known gaps in its ownership checker. The edge node drives simulated robots only until that changes and a safety review has been done.

## Why Blood and not the library

The edge node spec assumes the site runs the same Java runtime as the core. This spec departs from that for the site only.

| | Blood at the site | The library at the site |
| --- | --- | --- |
| Clustering | Not needed: one node per site | Available, unused |
| Testing failures | One seed replays network cuts, disk crashes and time | Would need a simulation layer |
| Rules for holding a job | Every order of events is searched | Covered by example tests |
| Shared workflows and tooling | Lost: the site has its own code and journal format | Kept |
| Maturity | Pre-alpha language | Established runtime |

The cost is a second language and a contract to keep in step. If Blood does not hold up, the contract stays and a Java site node can replace it without changing the core.

## Starting point

| Exists today | Where | Used for |
| --- | --- | --- |
| Baton rules: one holder, expiry, approval, confirmation by someone else | The Blood prototype, `baton.blood` | The heart of the site node |
| A search of every order of events for one job and three members | The Blood prototype, `baton_proof_tests.blood` | Extended for the new rules below |
| External task node: `ExternalTaskHandler.dispatch`, `completeExternalTask`, `failExternalTask` | Library core | Sending jobs to a site and getting results |
| `EventSource` and `publishEvent` | Library core | Feeding site events into workflows and triggers |

The kit spec already sends robot tasks through the external task node, "connected to the fleet simulation or a site edge node". The edge node is the second of those.

## How it fits together

```
 core (Java, Kin library)                site (Blood, one process)
┌──────────────────────────┐            ┌───────────────────────────┐
│ workflow: external task  │            │ jobs and batons           │
│        │        ▲        │   sync     │      │                    │
│        ▼        │        │ ◄────────► │ journal (SQLite)          │
│ site adapter: outbox,    │  over HTTP │      │                    │
│ inbox position per site  │            │ robots, sensors, console  │
└──────────────────────────┘            └───────────────────────────┘
```

There are two links, and they fail separately. The **core link** joins the edge node and the core. The **floor link** joins the edge node and each robot. Losing the core link is normal operation. Losing the floor link to a robot costs that robot its job.

## Jobs

A job is one piece of physical work, such as "pick 2 of SKU-118 from bin A-04".

| Field | Meaning |
| --- | --- |
| `id`, `attempt` | The library's external task id and attempt. The same pair sent twice is one job; a new attempt is a retry. |
| `kind`, `input` | What to do. Ids and quantities only, no personal data. |
| `undo` | `Easy`, `Costly` or `Permanent`: who must agree before a robot starts |
| `priority` | Set by the core |
| `check` | What confirms it, such as a scanner at the packing station |

**Life of a job**

1. **Open.** Waiting for a robot that can do it.
2. **Held.** One robot has the baton and renews it while working.
3. **Reported.** The robot says it is done.
4. **Done.** Something other than that robot has confirmed it.

A job can also end as **Failed** or **Cancelled**.

### Rules to add to the prototype

The prototype's current rules cover the steps above. A real site needs five more.

1. **The holder's time runs out first.** A robot counts its lease from when it *sent* the request. The edge node counts from when it *received* it, and adds a margin before giving the job away. The margin covers clock drift and the time a robot needs to stop. Clocks then need to run at about the same speed, but do not need to agree on the time.
2. **A restart is generous.** When the edge node restarts, it cannot tell how long it was down. Every held job gets a full lease and margin before it can move.
3. **A lost job is checked before it is repeated.** If a robot goes silent after starting, the item may already be picked. The job goes to a check first, by a sensor or a person, and then to Open or Done.
4. **A late report is a fact, not a finish.** Today the prototype refuses it. It must still be recorded, because something physical happened. If the job is waiting, the report sends it to a check. If another robot holds it, that robot is told to stop and the job goes to a check.
5. **A cancel waits for an answer.** Cancelling a held job is recorded at once, but the robot gets no other work until it confirms it has stopped or its lease and margin have run out.

Two smaller changes: a **sensor** becomes a kind of member that can confirm work but never hold it, and reports carry the baton's epoch, so an old attempt cannot be mistaken for a new one.

## The journal

- The edge node writes an event before acting on it. The event and the state change are saved in one SQLite transaction.
- Events have a site sequence number with no gaps, and are never edited.
- Robot positions and battery levels are kept in memory and not journaled.
- If the disk is full or fails, the edge node takes no new jobs, lets current holds run out, and alerts the site.

| Sent by the core | Sent by the site |
| --- | --- |
| `JobRequested`, `JobCancelRequested`, `PriorityChanged`, `PolicyPublished` | `JobAccepted`, `JobStarted`, `JobReported`, `JobDone`, `JobFailed`, `JobCancelled` |
| | `HoldExpired`, `LateReport`, `CheckNeeded` |
| | `RobotOnline`, `RobotOffline`, `RobotFaulted` |

## Sync

The edge node always starts the connection, so a site needs no open inbound port. One request carries both directions:

```
POST /v1/sites/{site}/sync
{ "protocol": 1, "journal": "j-7f3a",
  "events": [ { "seq": 412, "at": "2026-12-29T10:15:02Z", "type": "JobDone", "job": "…", "attempt": 0, "data": {…} } ],
  "coreSeqApplied": 88 }

200
{ "siteSeqApplied": 412,
  "messages": [ { "seq": 89, "type": "JobRequested", "job": "…", "attempt": 0, "data": {…} } ] }
```

**Rules**

- **Delivery may repeat; effects do not.** Each side sends everything after the last number the other side confirmed. A lost reply means the same events are sent again, and the receiver skips numbers it has already applied.
- **Order is kept.** The receiver applies events with no gaps. If one is missing, it answers with the last number it has, and the sender starts from there.
- **Bad events do not block the site.** An event the core cannot read is stored, flagged for an operator and counted as received. Later events for the same job are held until it is resolved.
- **A replaced journal is noticed.** `journal` names the site's journal. If a site comes back from an old backup, the numbers would no longer match, so the core refuses to sync until an operator accepts the new journal.
- **Versions are explicit.** A side that does not know the `protocol` refuses the request and changes nothing.

**When facts collide.** If the core cancels a job the site has already finished, both facts stand. The edge node answers with `JobDone`, and the core starts follow-up work such as returning the item to stock.

**Long outages.** After the supported offline period, the edge node finishes the jobs already held, starts no new ones and alerts the supervisor.

**Security.** Each site has its own token. Blood's TLS is unaudited, so the edge node does not do its own encryption: it talks to a proxy on the same machine, which holds the encrypted connection to the core.

## The core side

A new module, `kin-edge`, holds a site adapter:

- **Sending.** It implements `ExternalTaskHandler`. `dispatch` saves the job to a durable outbox and then completes, so a workflow can hand over work while the site is offline.
- **Receiving.** It saves its position per site only after an event has been handed on. A crash in between repeats the event, which is safe because job results and event triggers can both be repeated.
- **Results.** `JobDone` and `JobFailed` call `completeExternalTask` and `failExternalTask`.
- **Results nobody is waiting for.** If the step has already ended, the adapter publishes a `site-late-result` event. A trigger on it can start the follow-up workflow.

**Three things to settle in the library**

| Gap | Today | Needed |
| --- | --- | --- |
| Cancelling an external task | `stopStepWork` in `WorkflowEntity` does nothing for `external` nodes, so the outside system is never told | A cancel method on `ExternalTaskHandler`, doing nothing by default so existing handlers still compile |
| Telling a retry from a repeat | A retried step sends the same task id, and `ExternalTask` has no attempt number. A site would ignore the retry as a repeat, and a late failure could end the wrong attempt | Add the attempt to `ExternalTask`, and let results carry it back |
| Step timeouts | A timed-out external step is retried, then fails, although the site may just be offline | No library change. Workflows must set a `timeout` longer than the supported offline period, and the guide must say so |

**Robots belong to the site.** Robots run by the edge node are not registered as `RobotEntity` in the core, so there is one owner and nothing to merge. The core can show their last reported status, marked with its age.

## Milestones

Each one can be shown on its own.

### 1. Cut the link, in simulation

The edge node, ten simulated robots, sensors and a stand-in core run in one test process with simulated time, network and disk. The new baton rules are built here.

**Done when**

- An eight-hour simulated shift with the core link cut for most of it finishes every job sent before the cut, and the stand-in core ends with exactly the site's events, each applied once.
- The same checks hold over 1,000 seeded shifts that mix link cuts, lost and repeated replies, silent robots, edge node crashes and disk crashes.
- In every run, no two robots work on a job at once, no item is picked twice, and no accepted job disappears.
- A failing run prints a seed that replays it.
- The search in `baton_proof_tests.blood` covers the five new rules. Breaking each rule on purpose makes a check fail.

### 2. A real process

`edge serve` runs with a SQLite file and HTTP, with a terminal view of robots and jobs, and with a stand-in core as a second process.

**Done when** killing the edge node with `kill -9` during a shift loses no recorded event, and the demo runs from one command: pull the link, watch work continue, restore it, watch the backlog drain.

### 3. Connected to Kin

The site adapter, cancellation and attempt numbers for external tasks, and a workflow in the example that sends work to the edge node.

**Done when**

- Scenario 1 of the edge node spec (cut the network mid-shift) passes with the real library.
- Scenario 2 (cancelled while offline) passes: both facts are kept and a return-to-stock job runs.
- Stopping either side at any point during a sync loses nothing and applies nothing twice.

### 4. A fuller site

Closed zones, emergency stop, a blocked aisle re-planned by fixed rules, and two sites under one core. This covers scenarios 5 and 7, and scenario 3 without a model.

**Later:** the local model (scenarios 3, 4 and 6), then ROS 2 through a separate bridge process.

## Changes to the site edge node spec

If this spec is accepted, that document needs these edits:

| It says | It should say |
| --- | --- |
| The edge node uses the same Java runtime and runs its workflows and agents on the library | The first version is a Blood program, joined to the core by the sync contract |
| Local journal store is an open question | SQLite, one file per site |
| Whether the edge joins the core's cluster is an open question | It does not |
| The fleet layer assigns robots | The edge node assigns jobs. Open-RMF is considered when ROS 2 is added |
| Workflow graphs are published from the core to the edge | Not in the first version. The core sends jobs |

The library spec's open question about where robot entities live is also answered for these sites: at the site.

## Risks

| Risk | What we do |
| --- | --- |
| A Blood release breaks the edge node | The compiler version is pinned. Upgrades are a separate change that must pass every milestone's checks |
| A bug in Blood itself loses data or breaks a rule | Simulated robots only. The core's copy of the history can be compared with the site's |
| The two sides drift apart | One JSON Schema for the sync messages, kept in this repository, with sample messages both sides test against |
| Simulation hides real problems | Milestone 2 repeats the main checks with real processes, files and sockets |

## Decisions to confirm

| Question | Recommendation | Affects |
| --- | --- | --- |
| Is a second language at the site acceptable? | Yes, for simulated sites, and review it after milestone 2 | Everything |
| Longest supported offline period | 8 hours, the target in the edge node spec | Milestones 1 and 3 |
| Lease and margin | Start with a 30-second lease and a 10-second margin, then tune them in simulation | Milestone 1 |
| Who may check a lost job | A sensor where there is one, otherwise a person | Milestone 1 |
| Where the sync schema lives | This repository | Milestone 2 |
| Does milestone 3 wait for the library's own robot fixes? | No. The edge node uses external tasks, not `RobotEntity` | Milestone 3 |
