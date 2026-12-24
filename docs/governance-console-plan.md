# Governance console: plan

Status: phase 0 (core) built 2026-12-19; phases 1 to 4 built 2026-12-20, except the usability session and the Playwright suite (see phase 4). Where the build differs from this plan:
- Changed 2026-12-20: governance is an add-on module, `durable-agents-governance`, added with `DurableAgents.builder(system).extension(Governance.extension())` and reached with `Governance.of(runtime)`. Core has a small extension point (`RuntimeExtension`, and `RuntimeOverrides` for the settings the runtime reads while running) and keeps plain controls without roles or audit. The package names did not change, so stored policy versions and audit entries still load. Each node says which extensions it runs, and a node that hears a different list logs an error and puts `ExtensionsDiffer` on the activity feed; it does not refuse to start.
- The controls are a Java API, `Governance.of(runtime)`. Each method takes a `Principal`, checks its role and scope, requires a reason where the action needs one, and writes an audit entry. The HTTP API and `ConsoleAuth` come with the console module in phase 1.
- The policy cache gets each new version over a cluster topic, the same way the agent control cache does, and loads the current policy at start. It does not use Distributed Data.
- The audit log is an `AuditLog` interface. The default keeps one journal entity per day, so it is as durable as the journal and needs no extra table. A search covers at most 92 days.
- Autonomy applies to tool calls only, not to calls to other agents. A rule the policy sets for a tool takes precedence over the autonomy level. The application's own `ApprovalPolicy` sees the result and can only make it stricter.
- Pausing a trigger or a robot is stored in the policy, so the pause survives restarts and reaches every node. A paused schedule trigger skips its runs; "run now" works while it is paused.
- A policy budget replaces the declared budget. A policy assignment for a workflow or node replaces the application's `AssignmentPolicy`, still within the node's own kinds.
- A blocked model is replaced by its fallback when a turn starts. A turn with no usable model fails with `MODEL_BLOCKED`.
- Retry and skip work on steps that are running or waiting. A failed instance can't be retried; start a new one. Both actions stop the step's work: they cancel its agent turn, close its task, take back a robot's task, and cancel a child instance. Cancelling a workflow does the same for every open step.
- Reassigning moves a task to a person or back to a role's inbox. A task given to an agent or robot is moved with retry instead.
- Not built yet: the read tables (projections), previews, and the indicator showing when every node has a policy change. These come with the console screens that use them (phases 1 and 2).

Phase 1 (daily use) built 2026-12-20, in the new module `durable-agents-console`:
- **API:** `/api/v1` on Pekko HTTP: `me`, `home`, `search`, `approvals` (list, one, claim, decide, decline, delegate, bulk) and a server-sent `stream` of changes (topic and id only, no payloads). Every action goes through `Governance`, so it is checked against roles and scopes and audited.
- **Sign-in:** `ConsoleAuth` with three kinds: `devUsers` (names and passwords in code; the console logs a warning), `OidcAuth` (authorization code flow; the ID token's RS256 signature, issuer, audience, expiry and nonce are checked; the application maps claims to roles) and `trustedHeader` (a proxy names the person). Sessions are HMAC-signed cookies (HttpOnly, SameSite=Strict, Secure when configured), so any node with the same signing key reads them and there is no session table. Changes need the session's CSRF token in `X-CSRF-Token`, and an `Origin` header, when sent, must be the console's own. Responses carry a strict Content-Security-Policy.
- **Front end:** TypeScript, Vite and Preact, built into the module's resources. Deviation: the built files are committed, so building the library needs no Node; `npm run build` in `console/frontend` regenerates them, and `npm test` there tests the workflow edits. The typeface (Atkinson Hyperlegible) is bundled, so nothing loads from elsewhere.
- **Screens:** home (only what needs action), approvals inbox (list and detail, the keys from this plan plus `c` to claim and `x` to select, bulk approval of calls to the same tool asked by the same rule after a preview of every argument set, "edit and approve" with a form built from the tool's input schema with changed fields highlighted), command palette (`⌘K`).
- **Explaining an approval:** the approval's details now carry the turn, the tool call and the rule that asked (mode, condition, role and the limits and skill settings it read). The console turns these into "Asked because the rule args.amount > settings.refundLimit was true: amount is 95, refundLimit is 50", lists the results of the turn's earlier tool calls as the data the agent used, and says what each decision does.
- **Claiming:** a task offered to a person is accepted (audited). Deviation: a task waiting in a role's inbox cannot be accepted in the core, so the console records a claim for 15 minutes, shared with every console node over the activity feed, which ends when the task closes. It is not audited.
- **Read model:** deviation: the projections are not built. The console keeps an in-memory read model on each console node: workflow instances read from the journal at start (up to 5,000) and kept current from the activity feed, and per-agent numbers for today. Open tasks are read from the inboxes when asked. This suits thousands of instances, not millions.
- **Notifier:** the interface is in place (`approvalWaiting`, `alert`, `reviewRequested`); the console calls it for new tasks, failed instances and paused agents. Notices carry ids, titles and links, never payloads.
- Tested in `ConsoleTest`: sign-in, CSRF and origin checks, role and amount scopes in both lists, the explanation, claim, approve, bulk approve, reject with a reason, and the audit entries for decisions and refusals. Checked in a browser: an approver cleared the example's approvals from the keyboard, and on a 390-pixel-wide phone layout.

Phase 2 (control) built 2026-12-20:
- **API:** `agents`, `agents/{type}` (and `pause`, `resume`, `rollback`, `rollout`), `policy`, `policy/history`, `policy/preview`, `policy/change` and `policy/revert`.
- **Agents:** the list and the agent page as planned. Deviation: today's numbers (turns, failures, slowest 5%) come from the turns the console's node saw finish since it started; spend comes from the budget when a daily limit is set, otherwise from the same turns.
- **Preview:** `Governance.preview` puts each tool call of the last 7 days that changes something through the approval rules twice, under the policy in force and under the draft, and counts what each autonomy level would have asked. It reads the session journals (or, when the journal cannot list ids, the sessions the console has seen) and the stored arguments. Hooks that ask are not replayed, and a call whose arguments were erased counts as asking. The test checks that the recount of the policy in force equals the approvals really asked.
- **Policies:** autonomy, limits, skill settings (the plan said limits; the example's refund limit is a skill setting, so both are editable), daily budgets, tool switches and blocked models. Deviation: drafts live in the browser (local storage) until applied; the second review and scheduled changes are phase 4. A draft records the version it started from, and applying it after someone else changed the policy is refused.
- **Spread:** each node reports on the activity feed when it takes a newer policy version, and the page says when all nodes that are up have it.
- **History and revert:** every version with its diff; reverting makes a new version with an old one's settings. Diff lines now name each value even when a whole section is new.
- Tested in `ConsoleTest`: the agents list and page, the preview's numbers against a recount, Limited to Approve applied with the expected version and refused with a stale one, a small refund then asking, history, revert, pause with a reason shown on the list, and the audit entries. Checked in a browser against the example: a change to autonomy and the refund limit applied and reverted from the history page.

Phase 3 (everything else) built 2026-12-20:
- **API:** `workflows` (list, one version with the one before, `validate`, `publish`), `workflow-parts` (the agents, tools, abilities, roles, outside systems and workflows a step can use), `instances` (filter by workflow, status, subject, id and age; one instance with its spec, steps and open tasks; `cancel`, `retry`, `skip`), `tasks/{id}/reassign`, `participants` (and robot and trigger controls), `audit` and `audit.csv`, `subjects/{id}/preview` and `erase`.
- **Workflows:** deviation: the graph is a small component of the console's own (steps laid out by distance from the start), not code shared with the viewer, which is plain JavaScript. It shows step states, the differences from the previous version, and validation problems on their nodes. Instances read from the journal at start have no subject id until they next move, because the instance status does not carry it.
- **Participants:** people with presence, capabilities and the tasks they hold, each with reassign; robots with the last report and pause or resume. Deviation: "take offline" is the same control as pause, as in the core. Console roles are not shown, because the directory knows capabilities, not console roles.
- **Audit:** search and CSV export. Cells a spreadsheet would read as a formula get a leading quote mark.
- **Erasure:** the preview counts the subject's payloads (a new `PayloadStore.countSubject`, in memory and in Postgres) and lists the instances and sessions this console has seen with that subject. Erasing needs the admin role, a reason and the subject id typed out.
- Tested in `ConsoleTest`: publishing refused with errors that name the node, then published; instance filters; the instance page; reassign, retry and skip, each refused without a reason; cancel refused without the role; participants listed; audit search and CSV; erasure preview refused to an operator, then erase refused with the wrong id and done with the right one. Checked in a browser against the example.

Phase 4 (finish) built 2026-12-20:
- **Second review:** a policy change that gives agents more room (`Governance.loosens`) is a proposal. It waits until a second policy admin approves it; the proposer cannot review their own, a rejection needs a note, and the proposer or another admin (with a reason) can withdraw it. The proposals live in the policy entity, so they survive restarts. `Console.Options.withSecondReview(false)` turns the rule off. Deviation: the rule is the console's. Code that calls `Governance.changePolicy` directly is not held to it; `Governance.proposePolicy` takes `needsReview` from the caller.
- **Scheduled changes:** any proposal can carry a time, up to a year ahead. The policy entity applies it with a timer, which is re-armed after a restart; the entity is remembered, so it is not passivated while a timer runs. A change approved after its time applies at once. When it applies, its changes are applied to the policy in force then, not to the version it was proposed against; a change that no longer applies marks the proposal "could not apply".
- **API:** `policy/propose`, `policy/proposals`, `policy/proposals/{id}/review` and `withdraw`. `policy/change` refuses a loosening change while second review is on. Home lists the proposals waiting for the signed-in admin.
- **Notifier:** now also called for reviews requested and, once a day per agent, when an agent passes 80% of a daily token or spend budget. The example logs every notice.
- **Phone layout:** checked at 390 pixels for the approvals inbox (phase 1) and the reviews page: no sideways scroll, and Approve, Reject and Withdraw are full-size buttons.
- **Not done:** the usability session with three new people needs people, so it has not happened. The Playwright end-to-end suite is not written: the flows are covered by `ConsoleTest` against the HTTP API and were checked by hand in a browser against the example.
- Tested in `ConsoleTest`: a loosening change refused by `policy/change` and sent for review instead, refused to a viewer, the notifier called, the review listed on the second admin's home and not the proposer's, self-review refused, a rejection without a note refused, approval applying it with the proposer and reviewer in the version's reason, a withdrawn proposal never applying, and a change scheduled two seconds ahead applying by itself.

A web console, shipped as a new module `durable-agents-console`. In it, people who run an application built on Durable Agents can:
- see what needs them
- decide approvals
- set limits and autonomy
- pause, roll back and cancel
- see who changed what

The library spec currently lists a management console as out of scope ("applications build their own"). This plan brings it in scope. The commerce kit's ops console then reuses this console's API and screens and adds its own domain screens, such as orders and the warehouse map.

## Who uses it

| Role | Can |
|---|---|
| Viewer | See everything they are scoped to; change nothing |
| Approver | Decide tasks and approvals for their roles; accept, decline and delegate |
| Operator | Pause and resume agents and sessions; cancel, retry and skip workflow steps; reassign tasks; pause robots and triggers |
| Policy admin | Change autonomy levels, limits, budgets, tool and model switches and skill settings; publish workflow specs and agent versions |
| Admin | Manage users and roles; erase a data subject |

A role can be limited to a scope: an agent type, a workflow type or a capability. For example, "approver for `approve-refund` up to 500" or "operator for returns workflows only".

## What already exists to build on

| Need | Existing API |
|---|---|
| Pause, resume or roll back an agent type | `Agents.pause`, `resume`, `rollback`, `status` |
| Pause or resume one session | `Agents.pauseSession`, `resumeSession` |
| Spend today | `Agents.dailyUsage` |
| Approvals and tasks | `Tasks.pending`, `pendingFor`, `get`, `accept`, `decline`, `delegate`, `decide` |
| Workflow specs | `Workflows.validate`, `publish`, `spec` |
| Instances | `Workflows.status`, `details`, `cancel` |
| People's presence | `Directory.setPresence`, `find`, `workload` |
| Robots | `Robots.all`, `view` |
| Rules read at the time of each call | `ApprovalPolicy.ruleFor` and `limits`, called on every tool call |
| Erasure | `DurableAgents.erase(subjectId)` |
| Live events | The activity stream; `DurableAgentsListener.onControlEvent` |

## What the core is missing

1. **A policy store that can be changed while running.** `ApprovalPolicy` is an interface the application implements in code. Add a `PolicyEntity`: one event-sourced entity for the cluster, with a replicated read cache like `AgentControlCache`. It holds:
   - autonomy level per agent type (Suggest, Approve, Limited, Full, as in the commerce kit spec)
   - approval rule overrides per agent and tool
   - limits read by `ASK_ABOVE_LIMIT` conditions
   - budget overrides per agent type
   - tool switches: on, ask always, or off
   - model switches: block a model, which forces the fallback
   - assignment rules: which participant kinds may take each capability
   - skill settings, from [agent-skills-plan.md](agent-skills-plan.md)

   A built-in `ApprovalPolicy` reads this store. The application's own policy can still veto. Every change is a new policy version with a diff.
2. **An audit log.** Every control action is recorded with who did it, the reason, the time, and the state before and after. This covers pause, rollback, policy change, decision, cancel, retry, skip, erase and role change. Some actions already record `by` (for example `AgentPaused`), but there is no single place to search them.
3. **Sign-in and permissions.** A `ConsoleAuth` interface turns a request into a principal with roles and scopes. The library ships:
   - built-in users for development
   - one OpenID Connect adapter
   - an extension point for the application's own

   The principal's id is what goes into `by` on every command.
4. **New controls:**
   - pause all agents at once
   - cancel a turn (`CancelTurn`, shared with the agent-calls plan)
   - retry a failed workflow step
   - skip a step with a given output
   - reassign an open task
   - pause, resume or run a trigger now
   - pause a robot
   - send a set share of new sessions to a new agent version, which is a gradual rollout by session hash
5. **Read tables for lists and search.** The dev viewer finds instances by scanning the journal's first 2,000 ids. The console needs projections (Pekko Projections) into query tables for:
   - instances
   - sessions
   - tasks
   - the audit log
   - spend per agent per day

   They go in Postgres in production, with an in-memory version for development.
6. **Previews.** "What would this change do?" answered from the journal:
   - how many of the last 7 days' tool calls would have needed approval at a new autonomy level or limit
   - how many open sessions a pause affects
   - how many payloads an erasure removes

## Screens

### 1. Home: what needs you

Only items that need someone to act, each with one click to act. When nothing needs you, the page says so.

- approvals waiting for you, oldest first, with time left before they escalate
- workflow instances that failed or are stuck past their timeout
- agents over 80% of their daily budget
- agents that are paused, and who paused them
- people with open tasks who are offline; robots that are faulted or offline
- policy changes waiting for a second person's review

### 2. Approvals inbox

- **Layout:** a list on the left, the selected approval on the right. It works on a phone as a single column.
- **The approval shows:**
  - what the agent wants to do, in words
  - the tool and its arguments
  - the agent's stated reason
  - the data it used: earlier tool results in the same turn
  - the rule that asked, for example "asked because amount 120 is above the limit 80 for Limited autonomy"
  - what happens on approve and on reject
- **Editing:** "Edit and approve" opens a form built from the tool's input schema, with changed fields highlighted.
- **Keyboard:** `j`/`k` to move, `a` approve, `r` reject (reason required), `e` edit, `d` delegate.
- **Bulk approval:** select several approvals with the same tool and rule and approve them together, after a preview of every argument set.
- **Claiming:** claiming an item shows the others that you have it, so two people don't decide the same approval.

### 3. Agents

- **List:** per agent type:
  - state and version
  - autonomy level
  - spend today against budget
  - turns today
  - share of turns that failed
  - slowest 5% of turn times
  - open approvals
- **Agent page:**
  - versions, with a diff of prompt, tools, model, budget and skills
  - rollout share
  - roll back
  - pause with a reason
  - recent turns, with links into the viewer's transcript
  - the agent's effective configuration and where each part came from (skills plan)

### 4. Policies

- **Autonomy:** one control per agent with four levels: Suggest, Approve, Limited and Full. Beside it, a preview from the last 7 days, for example "Limited would have asked 41 of 132 calls".
- **Limits, budgets, and tool and model switches:** set in forms that validate as you type.
- **Making a change:**
  - **Drafts:** every change starts as a draft and shows its diff.
  - **When it applies:** now, or at a set time.
  - **Second review:** raising autonomy, raising a limit or budget, or turning a guardrail or required skill off needs a second person. The commerce kit spec already says that moving an agent up a level is an audited event.
  - **History:** every policy version with its diff, and "revert to this version".
- **Speed:** a change reaches every node through the replicated cache within seconds. The page shows when all nodes have it.

### 5. Workflows

- **Specs:** versions with a graph diff. Publishing validates the spec and shows errors on the graph. Changed 2026-12-24: a new version is edited on the graph. Selecting a step opens its form, a + on a line adds a step there, and the draft is checked after each change. The JSON stays available beside the forms.
- **Instances:** filter by workflow, status, age and subject.
- **Instance page:** the graph (shared with the viewer) plus actions:
  - cancel
  - retry a step
  - skip a step with an output
  - reassign a task

  Each action needs a reason.

### 6. Participants

- **People:** presence, roles, capabilities and load. Reassign their open tasks.
- **Robots:** pause, take offline, and see the last report.
- **Triggers:** pause, resume, run now, next run.

### 7. Audit

- **Search** by who, what, target and time.
- **Each entry** shows the reason and the before and after.
- **Export** to CSV.

### 8. Data

- **Erase a subject.** The console first shows what will be erased: the number of payloads and the sessions and instances involved. The person then types the subject id to confirm.

## UX rules

- **Attention first.** The home page lists only what needs action.
- **Show the effect before confirming.** Every change shows the number of sessions, instances or calls it affects, and a diff.
- **Reversible by default.** Policy changes can be reverted. Pause and resume need no confirmation. Cancel, skip and erase need a reason, and erase also needs the typed id.
- **A reason on every control action.** The reason appears in the audit log and on the thing that was changed.
- **Live without jumping.** New items arrive over server-sent events. They are marked as new and never reorder the list under the cursor.
- **Fast to drive:**
  - a command palette (`⌘K`) to go to any agent, workflow, instance, person or action
  - shortcuts for the inbox
  - every page has its own link
- **The same words as the API:** pause, resume, roll back, approve, reject, delegate.
- **Accessible:**
  - WCAG AA contrast
  - everything works from the keyboard
  - state never shown by colour alone
- **Approvals work on a phone.**
- **Notifications through a plug-in.** A `Notifier` interface lets the application send new approvals and alerts to its own channels. The library sends nothing itself.

## How it is built

- **API:** a JSON API under `/api/v1` on Pekko HTTP, with server-sent events for live updates. Every screen uses only this API, so the same actions can be scripted.
- **Front end:**
  - TypeScript built with Vite at build time and bundled into the module's jar, so users still add one dependency
  - a small component set: list, detail, form from JSON schema, diff, graph
  - the workflow graph code is shared with the viewer
- **Security:**
  - session cookies with CSRF protection
  - every endpoint checks role and scope on the server
  - secrets and tokens are never shown
  - payloads are shown only to roles allowed to see the subject's data

## Phases

| Phase | Scope | Done when |
|---|---|---|
| 0. Core | `PolicyEntity` and its cache; audit log; `ConsoleAuth` and roles; `CancelTurn`; retry and skip a step; reassign a task; trigger and robot controls; gradual version rollout; projections | Each control has an API, is checked against roles, and writes an audit entry; a policy change reaches all nodes in a cluster test |
| 1. Daily use | Console shell, sign-in, command palette, home, approvals inbox | An approver clears a queue of 20 mixed approvals from the keyboard, and on a phone |
| 2. Control | Agents list and page; policies with previews, drafts, history and revert | Moving an agent from Approve to Limited shows the preview, applies, and can be reverted |
| 3. Everything else | Workflows, participants, audit search, erasure | Every action in the role table can be done from the console |
| 4. Finish | Second review, scheduled changes, the `Notifier` interface, phone layout, a usability session with three people who haven't used it before | The usability session's top issues are fixed |

## Tests

- **Permissions matrix:** every role against every endpoint. Allowed actions succeed, and the rest are refused with 403.
- **Audit completeness:** every control endpoint writes an audit entry with who, reason, before and after.
- **Policy spread:** in a 3-node cluster, a change applies on all nodes, and calls made after it use the new rule.
- **Previews:** the numbers match a recount of the journal in a fixture.
- **End to end:** Playwright runs the main flows: approve, edit and approve, pause, change autonomy and revert, retry a step, erase.

## Decisions to make

1. **A separate console module, or grow the viewer.** Recommended: separate. The viewer stays a read-only dev tool, and the console is what runs in production.
2. **Front-end stack.** Recommended: TypeScript with Vite and a small UI library such as Preact, bundled into the jar.
3. **Where policy lives.** Recommended: the console's policy store is the default `ApprovalPolicy`. An application that already implements `ApprovalPolicy` can wrap it and veto.
4. **Query store.** Recommended: Postgres projections in production, in-memory in development. The console doesn't run on the journal-scan approach.
5. **Sign-in.** Recommended: the `ConsoleAuth` extension point, built-in users for development, and one OpenID Connect adapter.
6. **Autonomy levels.** Recommended: move the four levels from the commerce kit spec into the library as a policy setting that sets approval modes, so every application gets them.
