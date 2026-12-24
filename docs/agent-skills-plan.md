# Agent skills, profiles and hooks: plan

Status: phases 1–4 built 2026-12-19, with the on-demand loading of phase 5; the rest of phase 5 (`SKILL.md` folders and the skill test kit) built 2026-12-20. Not built: skills published while running (see below), and the effective configuration in the viewer, which the console's agent page shows instead (where each tool, rule and setting came from). Where the build differs from this plan:
- `SkillFolder` reads a folder with a `SKILL.md` (YAML front matter, then the instructions) into an ordinary `Skill`, from a path or from the class path. Text files beside it become resources; files that are not text (scripts included) are skipped and listed, links that leave the folder are skipped, and each file is capped at 256 KiB and the folder at 2 MiB. Keys this library does not use (`license`, `allowed-tools`) are ignored. Tools are named with their approval rules; hooks still come from code. Every problem in the front matter is reported at once. A folder's `tests/` holds scenarios for the test kit and is not a resource.
- `SkillTestKit` checks one skill without a model or an actor system: the rendered instructions, problems found without running (conditions that do not parse, settings named but missing, defaults of the wrong type, rules that ask without a role, an on-demand skill without a description), what a call would do under the skill's `BEFORE_TOOL_CALL` hooks and rule, scenarios from JSON files, and a comparison with tool calls recorded in real sessions. The kit judges the skill alone; the policy and the rest of the agent can only make a call stricter, and `Governance.preview` answers for the whole agent.
- Skills, profiles and hooks are resolved once, when `DurableAgents.Builder.start()` registers each agent; the registry holds the resolved definition. A conflict fails `start()` with every problem listed.
- Skill references name one exact version or the latest; there are no version ranges.
- Guardrails stay a synchronous check that runs before the `BEFORE_OUTPUT` hooks; they are not rebuilt as hooks.
- On-demand loading (`use_skill`, `read_skill_resource`) came early. A loaded skill stays loaded for the rest of the session, because the load is a recorded tool result.
- Setting values set while running come from the policy (`PolicyChange.SetSkillSettings`, see [governance-console-plan.md](governance-console-plan.md)), checked against the skill's settings schema. `Services.skillSettings` can override them in code. Approval conditions read them as `settings.<name>`.
- Declarative hooks published while running live in the policy (`PolicyChange.SetHook` and `RemoveHook`), for one agent type or all of them. They run before the agent's own hooks. A condition that does not parse is refused. Removing a hook counts as loosening the policy.
- Skills themselves are not published while running. A changed skill needs a new agent version, so a running version never changes under its sessions.
- A hook decision that makes no sense at its point (for example `DENY` at `TURN_START`) is ignored and recorded as `IGNORED_<kind>`. Hook failures are recorded as `FAILED_OPEN` or `FAILED_CLOSED`.
- Replay with `ReplayOptions.runningHooks()` runs only the tool hooks again (`BEFORE_TOOL_CALL` and `AFTER_TOOL_CALL`), on the recorded arguments and the tool's raw recorded result, and notes each difference.

A **skill** is a named, versioned package that gives an agent one ability. It holds:
- instructions
- the tools the ability needs, with their approval rules
- reference material
- settings with defaults
- hooks

Agents get skills directly or through **profiles**, which they inherit from. **Hooks** let a skill or profile check or change what happens at fixed points in a turn.

Example: a `refund-handling` skill has:
- instructions on the refund rules
- the tools `lookup_order` and `issue_refund`, with approval when `args.amount > settings.maxAmount`
- a setting `maxAmount`, default 80
- a hook that refuses `issue_refund` for orders older than 60 days

Any agent that handles returns adds the skill instead of copying the prompt text and the tool grants.

## What exists today

An `AgentDefinition` ([AgentDefinition.java](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/AgentDefinition.java)) holds everything directly:
- one `PromptTemplate` (an id, a version and the text)
- tool grants
- output schema, model, budget and memory
- retries, timeouts and guardrails
- capabilities

There is no way to share parts between agents, other than Java code that builds definitions. Guardrails are the only hook. They check the final output ([AgentSessionEntity.java:768](../durable-agents/core/src/main/java/com/provenmap/durableagents/agent/internal/AgentSessionEntity.java#L768)). `ApprovalPolicy` can change an approval rule at call time.

Skills, profiles and hooks build on these pieces. An agent definition's own fields become its built-in skill, so existing agents work unchanged.

## Skills

### What a skill declares

| Part | Notes |
|---|---|
| `id`, `version`, `description` | The description is what the model sees when the skill is loaded on demand |
| Instructions | Text sections, with settings available as `{{settings.name}}` |
| Tools | Tool grants with approval rules; conditions can read `settings` |
| Resources | Reference text, examples and schemas, included in the instructions or fetched by the model with a `read_skill_resource` tool |
| Settings | A JSON schema with defaults, for example `maxAmount: number, default 80` |
| Hooks | See "Hooks" below |
| Output schema | Optional; merged into the agent's output schema |
| Requires | Other skills it needs, by id and version range |

### Defining skills

- **In Java:** `Skill.builder("refund-handling", "3").instructions(...).tool(...).setting(...).hook(...).build()`, registered on the runtime as agents are.
- **From files:** a folder with a `SKILL.md` file (YAML front matter for id, version, description, settings and tools, then the instructions) and a `resources/` folder. The same folder layout as Claude's Agent Skills, so instructions written for those can be read (decision 1). Scripts in a skill folder are never run.
- **Published while running:** skills made of files and declarative hooks can be published like workflow specs, without a redeploy. Java hooks and new tools still need a deploy.

### Loading

- **Always on (default):** the skill's instructions go into the system prompt, and its tools into the tool list.
- **On demand:** the model sees only the skill's id and description, and calls `use_skill(id)` to load the instructions and tools for the rest of the turn or session. This keeps prompts small for agents with many skills. The load is a recorded tool call, so replay sees exactly what was loaded.

### Settings

Settings are set at several levels. The most specific one wins:
1. the skill's default
2. a profile
3. the agent definition
4. the console policy, per agent type (see [governance-console-plan.md](governance-console-plan.md))
5. per-turn overrides, for evaluations

Each turn records the settings it used, so a replay uses the same values.

## Profiles and inheritance

A **profile** is a reusable set of anything an agent definition can hold: skills, instructions, tools, hooks, guardrails, budget, model and memory. Agents and other profiles extend profiles:

```java
AgentProfile customerFacing = AgentProfile.builder("customer-facing", "2")
        .skill("pii-redaction", required())
        .skill("tone-of-voice")
        .budget(Budget.unlimited().perSession(40_000, "0.50"))
        .build();

AgentDefinition returns = AgentDefinition.builder("returns-planner", "4")
        .extend("customer-facing")
        .skill("refund-handling", settings("maxAmount", 150))
        .build();
```

Order, from general to specific: runtime defaults, then profiles in the order listed (a profile's own parents come first), then the agent definition, then console policy, then per-turn overrides.

### Merge rules

| Part | Rule |
|---|---|
| Instructions | Joined in order, each in its own section; a child can replace a section by id |
| Skills | Union by id; a child can pin a version, change settings or remove a skill, unless the parent marked it `required` |
| Tools | Union. The approval rule is the stricter of parent and child, unless the parent allows loosening |
| Budgets | The lower limit wins |
| Guardrails | All run; a child can't remove a parent's |
| Hooks | Chained: "before" hooks run from the most general to the most specific, "after" hooks in the reverse order |
| Model, memory, retries, timeouts | The child wins, unless the parent pinned the value |
| Output schema | The child's, which must still satisfy any schema a required skill declares |

`required` and pinned values are what let governance rules hold. For example, "every agent that extends `customer-facing` has `pii-redaction`" is enforced when the agent is registered, not left to each agent's author.

### Effective configuration

The runtime resolves each agent version into one effective configuration and shows where every part came from. The viewer and the console both show it, for example "tool `issue_refund`, approval above `settings.maxAmount`, from skill `refund-handling` v3, required by profile `customer-facing` v2".

## Hooks

### Hook points

| Point | Can |
|---|---|
| `turnStart` | Change the input, add context, refuse the turn |
| `beforeModelCall` | Add context, trim history, refuse the call |
| `afterModelCall` | Inspect the reply; flag or refuse it |
| `beforeToolCall` | Allow, deny with a message to the model, change the arguments, or require approval |
| `afterToolCall` | Redact or reshape the result before the model sees it |
| `beforeOutput` | Pass, reject and retry, or block. This is what guardrails do today, and guardrails become hooks at this point |
| `turnEnd` | Record, notify, update memory |
| `onFailure` | Classify the failure, notify |
| `onApprovalDecided` | React to a person's decision |
| `skillLoaded` | React to an on-demand skill being loaded |

### Kinds of hook

- **Java:** returns a `CompletionStage`, so it never blocks a thread.
- **Declarative:** a JSONata condition plus an action: deny, ask, set an argument, redact a field or add context. It can be changed while running from the console. Example: `when: "tool = 'issue_refund' and args.amount > 500", action: ask, role: finance`.
- **Remote (later):** gRPC, as tools are, for hooks written in other languages.

### Hooks in a durable runtime

- **Every change a hook makes is recorded.** What the model saw is already stored as the request payload (`inFlightRequestRef`). What a tool received is already stored as `execArgsRef`. A new `HookApplied` event records the hook's id, version, point, decision and reason.
- **Replay uses the recorded outcomes by default,** so a replay matches the original run. A replay can also run the hooks again, to test a new or changed hook against real past sessions before it goes live.
- **Each hook has a time limit and a failure rule.** On failure it either fails closed (the default for `beforeToolCall` and `beforeOutput`) or fails open. A hook that times out is recorded like one that fails.
- **Hooks don't call models in the first version.** A hook that needs a model should be a tool or a guardrail agent, so its cost is counted.

## Changes in the core

- **New types:**
  - `Skill`, `SkillRegistry`, `AgentProfile`
  - `Hook` and its point-specific interfaces
  - `DeclarativeHook`
- **`AgentDefinition.Builder`:** `extend(...)`, `skill(...)`, `hook(...)`.
- **`DefinitionResolver`** builds a `ResolvedAgent` from a definition, its profiles, the skills, and the policy settings. It checks `required` and pinned values, and refuses registration on a conflict.
- **`AgentSessionEntity`:**
  - resolves the agent once per turn
  - `TurnStarted` gains the skill set (ids, versions and a hash of the settings) and a reference to the composed system prompt
  - `buildRequest` composes the prompt from sections
  - `handleToolRequest` runs `beforeToolCall` hooks before the approval rule
  - `finishTurn` runs `beforeOutput` hooks where guardrails run now
- **Skill catalogue:** a `SkillCatalogEntity` holds skills and declarative hooks published while running, with versions, as workflow specs are.
- **Replay:** replay reads the skill set and hook outcomes from `TurnStarted` and `HookApplied`, and gains an option to run hooks again.

## Phases

| Phase | Scope | Done when |
|---|---|---|
| 1. Skills | Java skills with instructions, tools and resources, always on; resolution and recording; effective configuration in the viewer | The example's agents are rebuilt from skills; replay matches; the viewer shows where each tool came from |
| 2. Profiles | Profiles, inheritance, merge rules, `required` and pinned values | A required skill can't be removed; a child can't loosen an approval rule; conflicts are refused at registration |
| 3. Hooks | Java hooks at all points; `HookApplied`; guardrails become `beforeOutput` hooks; replay with recorded outcomes or by running hooks again | A `beforeToolCall` hook denies a call, the model sees why, and replay matches |
| 4. Settings and runtime changes | Settings schemas; values from the console policy; declarative hooks; skills published while running | Changing `maxAmount` in the console changes the next turn's approvals, with no redeploy |
| 5. On demand and files | `use_skill`; `SKILL.md` folders; a test kit to run one skill against recorded scenarios | An agent with 20 skills keeps its prompt small, and loads two skills when a case needs them |

## Tests

- **Resolution:**
  - every merge rule, with a parent and a child that disagree
  - `required` and pinned values
  - a diamond of profiles
  - version ranges
- **Hooks:**
  - every point, and every outcome at that point
  - failing open and failing closed
  - time limits
  - order in a chain
- **Recording and replay:** the skill set and hook outcomes are recorded; replay matches by default, and differs as expected when hooks run again.
- **Serialization:** the new events and the resolved skill set survive Pekko serialization.

## Decisions to make

1. **Read `SKILL.md` folders.** Recommended: yes, for instructions and resources only. Scripts are never run.
2. **Can a skill published while running add tools?** Recommended: only tools the application has already registered. New tool code needs a deploy.
3. **Can a child loosen a parent's approval rule?** Recommended: no, unless the parent says so for that tool.
4. **When does on-demand loading come?** Recommended: phase 5. Always-on skills cover most agents, and on-demand loading needs the most care in replay.
5. **Guardrails become hooks.** Recommended: yes. Keep `guardrail(...)` on the builder as a shortcut for a `beforeOutput` hook.
