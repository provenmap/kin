# Dev viewer visualisation: plan

Status: phases 1–5 built, 2026-12-19 and 2026-12-20, except the recorded walkthrough in phase 5.

Phase 1, as built:
- `app.js` is split into ES modules under `viewer/js/`: `ui.js`, `router.js`, `floor.js`, `workflow.js`, `session.js`, `participants.js` and `replay.js`. `app.js` stays as the entry point. The viewer serves `js/<name>.js` for plain lower-case names only.
- The live floor replaces the Cluster tab, which is gone; `#cluster` opens the floor. Node bands carry the per-node counts and, in demo mode, **Stop node**. Entities whose node has left the cluster wait in a "No node yet" band until they start on another node.
- `api/overview` returns the counters, 15 minutes of ten-second buckets per counter, cluster members, shard counts and every live entity as `[type, id, node, state, name, at, subjectId]`. The hub derives each entity's state from its activity notices. Counters cover only what the viewer's node has heard since it started; spend today counts from midnight UTC.
- The live stream is batched: one server-sent event every 250 ms holds an array of notices.
- Activity notices that move work now carry `from` and `to` (workflow started, step started, task assigned, task opened, tool call started, trigger fired; agent calls and hand-offs already did). The work map in phase 2 reads them.
- Search covers ids, workflow and agent names, and subject ids. It does not search start input, since payloads can hold customer data.
- `#/floor?simulate=N` draws N simulated entities on three fake nodes, with a working Stop node. With 1,000 entities the floor drew at 119 frames per second in Chromium on the development machine.

Phase 2, as built:
- The work map is its own view (`#/map`, key 2). Participants stand in five columns by kind (triggers and the application, workflow types, agent types, tools and systems, role inboxes, people and robots) rather than in the layered layout, which suits a flow graph less. People are shown one by one, not grouped by role: people carry capabilities, not roles.
- `api/flows?window=1m|5m|15m` returns participants and edges with counts, the kinds of notice behind each edge and its eight latest instances. `api/flows?instance=<id>` returns one instance's journey, which `#/map/<id>` numbers on the map in order. A trigger that starts a workflow is one edge, reported by the started instance; TriggerFired carries `from` and `to` only for agent targets.
- `api/agents` returns each agent type's latest and active version, paused, open tasks its sessions raised, tokens and spend today and its daily budget. The runtime keeps a daily total only for agents with a daily limit; for the others the viewer counts today's model calls itself, since it started, and says so. It also returns the average model cost per finished instance by workflow type, from the turns of agent steps.
- The participants board shows cards; a task reassigned between participants flies from card to card. Robots show on a bay grid when they report positions. Triggers count down to their next run and flash when they fire.
- The cost strip sits on the floor under the counters.

Phase 3, as built:
- **Step drawer** at `#/workflows/<id>/steps/<key>`, opened from a graph node, a step row or a timeline bar: who did it, the decision, each attempt and event, the input, the output and the workflow state after the step, and for an agent or plan step the path the agent took with a link to its session. `api/workflows/{id}/steps/{key}` returns the step's events and, when payloads are shown, their payloads. Phase 4 added the call tree for agent steps whose agent called other agents.
- **Plans open in place** under the parent graph rather than inside it: the drawer's "Show the plan here" draws the plan's graph, live, indented under its plan node, with "open it on its own" kept. Drawing the plan inside the parent's layout would move every node below it each time it opens.
- **Timeline:** a Gantt strip under the graph; waits for people, systems, robots, timers and events are hatched.
- **Scrubber:** a slider over the instance's events and a Play button. The page rebuilds the instance's state from the events it already loaded and redraws the graph, the timeline and the steps as they were. Live updates stop for that instance until "back to live".
- **Session transcript:** the Sessions view shows a transcript by default, with the event table one click away. `api/sessions/{type}/{id}/transcript` returns the events with payloads resolved. Whole model requests are not resolved: they repeat the conversation and are large.
- **`showPayloads`** is a viewer option (`DevViewer.Options.withPayloads`), off by default and on in the example. With it off, the drawer and the transcript say the payload is hidden. A payload the store no longer has shows as "erased, or never written": the store cannot tell the two apart.

Phase 4, as built:
- **Calls** (`js/calls.js`): the call tree and the waterfall are one picture. Each row is a model call, a tool call, a call to another agent or a hand-off, indented under the turn that made it, with a bar on one time axis; a call to another agent opens into that agent's turn, down to four levels. It shows in the Sessions view for the latest turn that called another agent (any turn can be picked with "calls" in the transcript), and in the step drawer of an agent step whose agent called another. `api/sessions/{type}/{id}/turns/{turnId}/calls` builds the tree from the sessions' journals. On the work map, agent calls and hand-offs were already edges between agent types from phase 2.
- **Failover:** "Stop node" outlines the band in red for a moment before the node halts; dots on a node that is down are faded until they start elsewhere. A panel on the floor, shown once anything has moved, counts what moved node, the steps redone and the model calls made again, with the latest moves. Steps redone are read from the journal of each moved workflow instance (a step key with more than one StepFinished; at most 200 instances). Model calls made again are counted from moved sessions whose last event on the old node was ModelCallStarted. `api/failover` returns these; `api/failover?workflow=<id>` returns one instance's moves without reading the journal, and the workflow graph marks the step that was under way when the instance moved as "↻ resumed". In a test run with two worker nodes, 85 entities moved, 0 steps were redone and 2 model calls were made again.
- **Scenario panel** on the floor, in demo mode only: a traffic slider (1–50 return requests a minute) and buttons, each with a caption saying what to watch. The viewer's own scenarios are: stop a node, robot fault, run the busiest agent out of budget and restore it, and replay the busiest agent's latest finished session against the application's replay model. The application adds its own through the new `DemoControls` interface, passed to `DevViewer.start(runtime, options, controls)`; the example's traffic generator implements it, with a changeable rate and "Send five large refund requests".
- Deviation: "run an agent out of budget" sets a policy daily budget of 0.0004 through the governance layer (`SetBudget`) instead of the agent's used spend, since the runtime counts a daily budget from when it is set. Turns stop with a budget error within seconds at the example's traffic. "Restore the budget" removes the policy budget.
- Deviation: the replay scenario uses another model (`DemoControls.replayModel()`, `demo-v2` in the example) rather than another prompt: the example has one prompt version per agent.
- `api/demo/traffic` (GET, and POST `{perMinute}` in demo mode), `api/demo/scenarios` and `api/demo/scenario` (POST `{name}`) back the panel. `api/info` carries `trafficPerMinute`.

Phase 5, as built:
- **Replay, side by side:** the Replay view draws the recorded path and the new path in two columns, one row per compared step (tool calls with their arguments, outputs, decisions), and marks the first difference. A run replay says the new path went its own way from there; a step replay says each step had the recorded inputs. The per-step table now shows the cost difference too. In a test run, a changed-mind return replayed with `demo-v2` diverged at the classifier's output (refundable false → true) and the decision (decline → refund).
- **Accessibility:** everything drawn as clickable (graph nodes, call rows, step rows, timeline bars, map edges) gets a tab stop and the button role, with its tooltip as its name, and opens with Enter or Space. Interactive drawings are groups, not images, so their parts are reachable. The floor canvas is described by a hidden list, one line per node band with its counts by state. The current view's tab carries `aria-current`. Focus is outlined. With reduced motion asked for, dots jump instead of flying, the work map draws no pulses, a reassigned task flashes instead of flying, and CSS animations are off.
- **README demo script:** "A five-minute demo" walks the five points in order, using the scenario panel.
- Not done: the recorded walkthrough. It needs a person at the screen; the README script is what to record.

The dev viewer is how people first see Durable Agents. This plan makes it show the whole system at once, show work moving between agents, people and robots, and make a node failure visible. It also covers the features in [agent-calls-plan.md](agent-calls-plan.md): calls between agents, hand-offs and call trees.

The viewer stays read-only outside demo mode. Controlling agents belongs to the console in [governance-console-plan.md](governance-console-plan.md).

## What a demo must get across in five minutes

1. Work moves between AI agents, people and robots, and you can see who has it.
2. Agents choose their own path. Two returns of the same kind can take different routes.
3. Stopping a node loses nothing. The work moves to another node and carries on from its last finished step.
4. Every step is recorded and can be replayed against a new model or prompt.
5. Spend is visible and bounded, and people can step in.

## What is weak today

The viewer ([index.html](../durable-agents/viewer/src/main/resources/com/provenmap/durableagents/viewer/index.html), [app.js](../durable-agents/viewer/src/main/resources/com/provenmap/durableagents/viewer/app.js)) has five tabs: Workflows, Cluster, Sessions, Participants and Replay.

- **No page shows the whole system.** The first screen is an empty list of workflow instances.
- **Scale is invisible.** The Cluster tab lists entity ids per node as text, so 200 sessions are a wall of ids.
- **Hand-offs are invisible.** When a task moves from an agent to a person, or a workflow sends work to a robot, nothing on screen moves.
- **Context gets lost.** A plan opens as a separate page, and an agent's path opens below the graph.
- **The session view is hard to read.** It is an event table plus a path. There is no readable conversation.
- **Raw log lines.** The live log prints `key=value` lines.
- **No way to go back in time.** You can't see an instance's state at an earlier moment.
- **Failover isn't shown, only its result.** A node card disappears and its ids reappear on another card.
- **No totals.** Cost appears per event, with no total per agent and no comparison against its budget.
- **No way between instances.** There are no links, no search and no deep links.

## Features

### 1. Live floor (the new first screen)

- **What you see:** one band per cluster node, with every live session, workflow instance and robot as a dot inside it. The dot's colour is its state, using the existing palette: running, waiting, retrying, failed. When a node stops, its dots move across to their new nodes.
- **Counters along the top:**
  - sessions active
  - workflows running
  - tasks waiting for people
  - robots busy
  - tokens per minute
  - spend today
- **Sparklines** show the last 15 minutes.
- **Interaction:** hover a dot for its id and state, and click it to open it.
- **Drawing:** Canvas 2D, so a few thousand dots stay smooth.

### 2. Work map

- **What you see:** a graph of participants: workflow types, agent types, people (grouped by role), robots, tools and triggers. An edge lights up when work passes along it, for example task assigned, agent step started, tool called, agent called, hand-off or event trigger fired.
- **Edges:** an edge's thickness is its volume over a chosen window (1, 5 or 15 minutes). Clicking an edge lists the recent instances that used it.
- **Why it matters:** it answers "who works with whom" at a glance, which tables can't. It is also where calls between agents become visible.

### 3. Workflow canvas

- **Plans open in place.** A plan node expands inside the graph to show its steps, and collapses again. The current separate page for a plan stays available as "open on its own".
- **Step drawer.** Clicking a step opens a side drawer with:
  - its input and output
  - who did it
  - the decision and note
  - attempts
  - the agent's path, for agent steps
  - the call tree, for agents that called other agents

  Inputs and outputs are shown only when payload display is switched on (see decision 2).
- **Timeline.** A Gantt strip under the graph shows each step as a bar from start to finish. Waits for people and timers are shaded, so you can see where the time went.
- **Scrubber.** A slider over the instance's events redraws the graph as it was at that event, and play animates the run. The viewer already loads the instance's events. The scrubber replays them in the page and makes no server call.

### 4. Agent calls (needs agent-calls phase 1)

- **Call tree:** for a turn, each call to another agent shows with its agent, mode, status, time and cost, down the whole chain. Hand-offs show as an arrow to the next session.
- **Waterfall:** a turn's model calls, tool calls and agent calls on one time axis, with nested calls indented.
- **On the work map**, agent calls and hand-offs are edges between agent types.

### 5. Session as a conversation

- **Transcript:** a readable view of a session: the input, each model reply, tool calls with arguments and results, approvals with who decided, and agent calls folded into one line each. Tokens and cost appear beside each model call. The current event table stays as the "Events" view.
- **Turn header:** the turn shows its version, prompt version and model.
- **Skills:** once [agent-skills-plan.md](agent-skills-plan.md) lands, the header also shows the skills in use, and the transcript shows each hook that changed something.

### 6. Participants board

- **People:** a card each with presence, the roles they take, open tasks and their oldest task's age. A task moves from one card to another when it is reassigned.
- **Agents:** a card each with version, paused or running, spend today against the daily budget, and open approvals.
- **Robots:**
  - a card each with a status light, its current task and its last report
  - a simple bay grid, when the fleet reports positions
  - the fault and disconnect buttons stay, in demo mode only
- **Triggers:** each shows its next run as a countdown. An event trigger flashes when it fires.

### 7. Cost and budget strip

- **Per agent type:** spend and tokens today against the daily budget, as a bar that turns amber at 80% and red at 100%.
- **Per workflow type:** average cost per instance.
- **Data:** `Agents.dailyUsage` and the turn events already hold the numbers.

### 8. Failover, shown as it happens

- **Before a node stops** (demo mode), its band is outlined.
- **While it stops:**
  - its dots fade, then move one by one to the band of the node they restart on
  - each instance's graph marks the step it resumed at
- **Counters**, read from the journal:
  - "steps redone: 0"
  - "model calls made again because they were in flight: n"

  A model call that was in flight when the node stopped is made again, by design. The viewer says so rather than claiming that no call was repeated.

### 9. Scenario panel (demo mode)

A side panel with scripted buttons and a caption that explains what to watch for:
- raise traffic
- stop a node
- make a robot fault
- send a burst of large refunds that need approval
- run an agent out of budget
- replay a session with another prompt

**Traffic:** a slider sets traffic from 1 to 50 returns a minute. The example's traffic generator needs a rate it can change while running, through a new `api/demo/traffic` endpoint.

### 10. Replay, side by side

- **Paths:** the recorded path and the new path, drawn next to each other, with the first difference marked.
- **Steps:** a per-step table with match, token and cost difference, as the report already has.

### 11. Moving around

- **URL links** for every view, for example `#/workflows/return-17/steps/review`, so a link can be pasted into chat.
- **Search box:** find by instance id, session id, subject id or order id (from the start input).
- **Pause live updates**, so the screen holds still while you explain it.
- **Projector theme:** dark, with larger text.
- **Shortcuts:** keys for the main views, and `/` for search.

## Server work

In [DevViewer.java](../durable-agents/viewer/src/main/java/com/provenmap/durableagents/viewer/DevViewer.java) and [ActivityHub.java](../durable-agents/viewer/src/main/java/com/provenmap/durableagents/viewer/ActivityHub.java):

| Endpoint | Returns | Source |
|---|---|---|
| `api/overview` | Counters and per-node entity lists with state | Activity hub, cluster state |
| `api/flows?window=5m` | Edges between participants with counts | New aggregation in the hub over activity events |
| `api/agents` | Per agent type: version, paused, spend and tokens today against budget, open approvals | `Agents.status`, `Agents.dailyUsage`, task inboxes |
| `api/sessions/{type}/{id}/transcript` | The conversation with payloads resolved | Journal plus payload store |
| `api/workflows/{id}/steps/{key}` | One step's input, output, decision and attempts | Journal plus payload store |
| `api/demo/traffic` | Sets the example's traffic rate (demo mode) | Example's `Traffic` |

- **Activity events carry the work map's edges.** Events that move work gain a `from` and a `to` participant: task assigned, step started, tool call started, agent call started and hand-off. The session and workflow entities already publish most of these events. They gain the two fields.
- **The live stream is batched.** At high traffic, the hub sends updates in batches every 250 ms, and the floor reads counters rather than every event.
- **Instance lists come from the hub.** They no longer come from scanning the journal's first 2,000 ids ([DevViewer.java:197-204](../durable-agents/viewer/src/main/java/com/provenmap/durableagents/viewer/DevViewer.java#L197-L204)). The hub already learns about entities from the activity stream. The scan stays only to fill the hub at startup.

## Front end

- **No build step.** The viewer stays plain JavaScript, split from one 1,128-line `app.js` into ES modules: `floor.js`, `workmap.js`, `workflow.js`, `session.js`, `participants.js`, `replay.js`, `router.js` and `ui.js`.
- **Drawing:**
  - SVG for graphs, trees and timelines
  - Canvas 2D for the live floor
  - no 3D, which would make the screen harder to read without showing anything more
- **Layout:** the layered layout in `layout()` is reused for call trees and the work map.

## Phases

| Phase | Scope | Done when |
|---|---|---|
| 1. Groundwork | Split `app.js` into modules; URL links; search; pause; projector theme; `api/overview`; live floor with counters | The floor shows 1,000 simulated entities smoothly, and a stopped node's dots move |
| 2. Who works with whom | Work map; `from`/`to` on activity events; participants board; cost strip; `api/agents` | A return's journey from trigger to agent to person to robot can be followed on the work map |
| 3. Inside an instance | Plans opened in place; step drawer; timeline; scrubber; session transcript | One instance can be explained from start to finish without leaving its page |
| 4. Agents together, and failure | Agent-call visuals (after agent-calls phase 1); failover shown as it happens; scenario panel; traffic control | The scenario panel runs the full demo in five minutes |
| 5. Finish | Side-by-side replay; accessibility pass; README demo script; a recorded walkthrough | Two people who haven't seen it before can tell back the five points after a five-minute demo with no explanation |

## Decisions to make

1. **Front-end stack.** Recommended: keep plain JavaScript with no build step. The viewer ships inside a jar and should stay easy to change. The console in the governance plan is a larger app and may use a build.
2. **Showing inputs and outputs.** Payloads can hold customer data. Recommended: a `showPayloads` viewer option, off by default and on in the example. Payloads of an erased subject show as erased.
3. **Viewer and console, one app or two.** Recommended: two. The viewer stays a read-only dev tool, and the console links to the viewer's pages in development.
4. **3D.** Recommended: none.
