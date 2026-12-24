// The form for one step of a workflow. Which fields it has depends on the step's type; the choices in them are what this
// application has registered. Fields the form does not know about stay in the spec as they were.
import { ComponentChildren } from 'preact';
import { allowKind, AssignTo, before, Branch, CALLING, clean, ENDS, KINDS, kindsOf, label, moveBranch, node, patch, Slot, Spec, SpecNode } from './specEdit';
import { Condition, Duration, Group, Inputs, Num, Param, Pick, Row, Text } from './fields';

export type Parts = {
  agents: { name: string; description?: string; inputs: Param[]; outputs: Param[] }[];
  tools: { name: string; description?: string; readOnly: boolean; inputs: Param[]; outputs: Param[] }[];
  capabilities: { name: string; kinds: string[]; limits: string[] }[];
  systems: string[]; roles: string[]; workflows: string[];
};

export const TYPES: { type: string; label: string; help: string }[] = [
  { type: 'tool', label: 'Use a tool', help: 'Calls one of the tools, such as a refund or a message.' },
  { type: 'agent', label: 'Ask an agent', help: 'An agent works on it and gives a result.' },
  { type: 'task', label: 'Give someone a task', help: 'Goes to a person, agent or robot able to do it.' },
  { type: 'human', label: 'Ask a role', help: 'Waits for anyone who holds a role to decide.' },
  { type: 'decision', label: 'Choose a path', help: 'Takes the first path whose condition is true.' },
  { type: 'parallel', label: 'Do things at the same time', help: 'Runs two or more paths, then waits for all of them.' },
  { type: 'plan', label: 'Let an agent plan', help: 'An agent picks the steps, from the tools you allow.' },
  { type: 'external', label: 'Call an outside system', help: 'Hands work to another system and waits for its answer.' },
  { type: 'event', label: 'Wait for an event', help: 'Continues when the event for this case arrives.' },
  { type: 'timer', label: 'Wait for a time', help: 'Pauses for a while.' },
  { type: 'subflow', label: 'Run another workflow', help: 'Starts it and waits for its result.' },
  { type: 'end', label: 'Finish', help: 'The workflow ends here with a result.' },
  { type: 'fail', label: 'Stop as failed', help: 'The workflow fails here, and undo steps run.' },
];
export const typeLabel = (t: string) => TYPES.find((x) => x.type === t)?.label || (t === 'join' ? 'Wait for all paths' : t);

const KIND_LABELS: Record<string, string> = { person: 'People', agent: 'Agents', robot: 'Robots' };

type PlanTool = { tool: string; approval?: { role?: string; when?: string }; compensate?: string };
type Retry = { maxAttempts?: number; backoff?: string; maxBackoff?: string };

/** Leaves an object out of the spec once nothing is set in it. */
const some = <T extends object>(o: T): T | undefined => (Object.keys(clean(o)).length ? clean(o) : undefined);
const text = (v: string) => (v.trim() ? v : undefined);

/** What a step's expressions can read: the workflow's input, and the results of the steps before it. */
function fieldsFor(spec: Spec, n: SpecNode, parts: Parts): string[] {
  const props = Object.keys((spec.inputSchema as any)?.properties || {});
  const out = props.map((p) => `input.${p}`);
  for (const b of before(spec, n.id)) {
    const at = `state.${(b.output as string) || b.id}`;
    if (b.type === 'task' || b.type === 'human') out.push(`${at}.decision`, `${at}.by`, `${at}.note`, `${at}.data`);
    else if (['agent', 'tool'].includes(b.type)) {
      const made = (b.type === 'agent' ? parts.agents : parts.tools).find((x) => x.name === b[b.type])?.outputs || [];
      out.push(...(made.length ? made.map((o) => `${at}.${o.name}`) : [at]));
    } else if (['plan', 'external', 'event', 'subflow'].includes(b.type)) out.push(at);
  }
  return out;
}

export function rolesOf(spec: Spec, parts: Parts): string[] {
  const own = spec.nodes.flatMap((n) => [n.role, n.type === 'human' ? n.escalateTo : undefined, (n.approvePlan as any)?.role,
    ...(((n.allow as any)?.tools || []) as PlanTool[]).map((t) => t.approval?.role)]);
  return [...new Set([...parts.roles, ...own.filter((r): r is string => typeof r === 'string')])].sort();
}

export function StepForm({ spec, n, parts, onChange, onInsert }: {
  spec: Spec; n: SpecNode; parts: Parts; onChange: (spec: Spec, field: string) => void; onInsert: (from: string, slot: Slot) => void;
}) {
  const set = (field: string, value: unknown) => onChange(patch(spec, n.id, { [field]: value }), field);
  const steps = spec.nodes.filter((x) => x.id !== n.id).map((x) => [x.id, label(x)] as [string, string]);
  const undoing = spec.nodes.filter((x) => x.compensate === n.id);
  const fields = fieldsFor(spec, n, parts);
  const roles = rolesOf(spec, parts);
  const agent = parts.agents.find((a) => a.name === n.agent);
  const tool = parts.tools.find((t) => t.name === n.tool);
  const assign = (n.assignTo || {}) as AssignTo;
  const ability = parts.capabilities.find((c) => c.name === assign.capability);
  const retry = (n.retry || {}) as Retry;
  const calls = CALLING.includes(n.type);
  const str = (k: string) => n[k] as string | undefined;
  const takes = calls && n.type !== 'timer' && n.type !== 'event';
  const params = n.type === 'tool' ? tool?.inputs || [] : n.type === 'agent' ? agent?.inputs || [] : [];

  return <div class="se-form">
    <Row label="Name" help={calls ? <>Later steps read its result as <code>state.{str('output') || n.id}</code>.</> : undefined}>
      <Text id="se-name" value={n.name} placeholder={n.id} onValue={(v) => set('name', text(v))} /></Row>

    {n.type === 'agent' && <Row label="Agent" help={agent?.description}>
      <Pick value={str('agent')} options={parts.agents.map((a) => [a.name, a.name])} onValue={(v) => set('agent', v)} /></Row>}
    {n.type === 'tool' && <Row label="Tool" help={tool?.description}>
      <Pick value={str('tool')} options={parts.tools.map((t) => [t.name, t.name])} onValue={(v) => set('tool', v)} /></Row>}
    {n.type === 'external' && <Row label="Outside system">
      <Pick value={str('system')} options={parts.systems.map((s) => [s, s])} onValue={(v) => set('system', v)} /></Row>}
    {n.type === 'subflow' && <Row label="Workflow">
      <Pick value={str('workflow')} options={parts.workflows.filter((w) => w !== spec.id).map((w) => [w, w])} onValue={(v) => set('workflow', v)} /></Row>}

    {n.type === 'decision' && <Decision spec={spec} n={n} steps={steps} fields={fields} onChange={onChange} onInsert={onInsert} />}

    {n.type === 'task' && <>
      <Row label="What is asked for"><Text value={str('title')} placeholder={label(n)} onValue={(v) => set('title', text(v))} /></Row>
      <Group label="Who can take it">
        <Row label="They must be able to" help={ability?.kinds.length ? `Registered for: ${ability.kinds.join(', ')}.` : assign.capability ? `Nobody is registered for this now, so the task goes to the shared inbox “${str('role') || assign.capability}”.` : undefined}>
          <Text value={assign.capability} options={parts.capabilities.map((c) => c.name)} onValue={(v) => set('assignTo', clean({ ...assign, capability: v }))} /></Row>
        <div class="se-checks" role="group" aria-label="Who may take it">{KINDS.map((k) => <label key={k}>
          <input type="checkbox" checked={kindsOf(assign).includes(k)} onChange={(e) => {
            const box = e.target as HTMLInputElement;
            const next = allowKind(assign, k, box.checked);
            if (next === assign) box.checked = true; // it was the last one ticked
            else set('assignTo', next);
          }} /> {KIND_LABELS[k]}</label>)}</div>
        <p class="se-sub">Only someone for whom</p>
        <Condition label="Only someone for whom" value={assign.when} onValue={(v) => set('assignTo', clean({ ...assign, when: v }))}
          fields={[...(ability?.limits || []).map((l) => `limits.${l}`), ...fields]} />
      </Group>
    </>}

    {n.type === 'human' && <>
      <Row label="What is asked for"><Text value={str('title')} placeholder={label(n)} onValue={(v) => set('title', text(v))} /></Row>
      <Row label="Who decides (role)"><Text value={str('role')} options={roles} onValue={(v) => set('role', text(v))} /></Row>
    </>}

    {n.type === 'timer' && (n.until !== undefined
      ? <Row label="Wait until"><Text value={str('until')} onValue={(v) => set('until', v)} /></Row>
      : <Row label="Wait for"><Duration label="Wait for" value={str('duration')} onValue={(v) => set('duration', v)} /></Row>)}

    {n.type === 'event' && <>
      <Row label="Event"><Text value={str('event')} placeholder="parcel-received" onValue={(v) => set('event', text(v))} /></Row>
      <Row label="Which one" help="The event must carry this value, so that it reaches the right case.">
        <Text value={str('correlation')} placeholder="input.orderId" options={fields} onValue={(v) => set('correlation', text(v))} /></Row>
    </>}

    {n.type === 'plan' && <Plan spec={spec} n={n} parts={parts} fields={fields} roles={roles} set={set} />}

    {n.type === 'parallel' && <Group label="Paths" help="All of them start together. Add steps to a path with the + on its line.">
      {(n.paths || []).map((p, i) => <div class="se-inline" key={i}>
        <Pick label={`Path ${i + 1}`} value={p} options={steps} onValue={(v) => v && set('paths', n.paths!.map((x, j) => (j === i ? v : x)))} />
        {n.paths!.length > 2 && <button type="button" class="btn ghost small" aria-label={`Remove path ${i + 1}`} onClick={() => set('paths', n.paths!.filter((_, j) => j !== i))}>✕</button>}
      </div>)}
      <p class="se-links"><button type="button" class="linkish" onClick={() => {
        const id = freshPath(spec, n);
        onChange({ ...spec, nodes: [...spec.nodes.map((x) => (x.id === n.id ? { ...x, paths: [...(x.paths || []), id] } : x)),
          { id, type: 'tool', name: `Path ${(n.paths?.length || 0) + 1}`, next: n.join }] }, 'path+');
      }}>Add a path</button></p>
    </Group>}

    {n.type === 'end' && <Group label="Result"><Inputs label="Result" value={str('result')} params={[]} fields={fields} onValue={(v) => set('result', v)} /></Group>}
    {n.type === 'fail' && <Row label="Reason"><Text value={str('reason')} onValue={(v) => set('reason', text(v))} /></Row>}

    {takes && <Group label={n.type === 'task' || n.type === 'human' ? 'What they are shown' : 'What it is given'}>
      <Inputs label="Input" value={str('input')} params={params} fields={fields} onValue={(v) => set('input', v)} /></Group>}

    {!ENDS.includes(n.type) && n.type !== 'decision' && n.type !== 'parallel' && (undoing.length > 0 && !n.next
      ? <p class="hint">Runs only to undo {undoing.map(label).join(' and ')}, so nothing comes after it.</p>
      : <div class="se-next"><Row label="Then go to"><Pick value={n.next} options={steps} onValue={(v) => set('next', v)} /></Row>
        <button type="button" class="btn" onClick={() => onInsert(n.id, 'next')}>Add a step after this</button></div>)}

    {calls && <Group label="Time limit and problems">
      {n.type !== 'timer' && <Row label="Give up after" help="Blank uses no limit of its own.">
        <Duration label="Give up after" value={str('timeout')} onValue={(v) => set('timeout', v)} /></Row>}
      {n.type === 'human' && <Row label="When time runs out, pass it to (role)">
        <Text value={str('escalateTo')} options={roles} onValue={(v) => set('escalateTo', text(v))} /></Row>}
      {n.type === 'task' && <Row label="When time runs out, pass it to someone able to"
        help="If nobody is, it goes to a shared inbox.">
        <Text value={str('escalateTo')} options={parts.capabilities.map((c) => c.name)} onValue={(v) => set('escalateTo', text(v))} /></Row>}
      {!['timer', 'human', 'event'].includes(n.type) && <div class="se-pair">
        <Row label="Tries"><Num label="Tries" value={retry.maxAttempts} onValue={(v) => set('retry', v ? clean({ ...retry, maxAttempts: v }) : undefined)} /></Row>
        {retry.maxAttempts !== undefined && <Row label="Wait between tries">
          <Duration label="Wait between tries" value={retry.backoff} onValue={(v) => set('retry', clean({ ...retry, backoff: v }))} /></Row>}
      </div>}
      <Row label="If it fails"><Pick value={n.onError} none="Stop the workflow as failed" options={steps} onValue={(v) => set('onError', v)} /></Row>
      {n.type !== 'timer' && <div class="se-next">
        <Row label="To undo it" help="Runs if the workflow fails later on.">
          <Pick value={n.compensate} none="Nothing" options={steps} onValue={(v) => set('compensate', v)} /></Row>
        {!n.compensate && <button type="button" class="btn" onClick={() => onInsert(n.id, 'compensate')}>Add an undo step</button>}
      </div>}
    </Group>}
  </div>;
}

function freshPath(spec: Spec, n: SpecNode): string {
  for (let i = (n.paths?.length || 0) + 1; ; i++) if (!node(spec, `${n.id}_path_${i}`)) return `${n.id}_path_${i}`;
}

function Decision({ spec, n, steps, fields, onChange, onInsert }: {
  spec: Spec; n: SpecNode; steps: [string, string][]; fields: string[]; onChange: (s: Spec, field: string) => void; onInsert: (from: string, slot: Slot) => void;
}) {
  const list = n.branches || [];
  const put = (i: number, b: Partial<Branch>, field: string) =>
    onChange(patch(spec, n.id, { branches: list.map((x, j) => (j === i ? { ...x, ...b } : x)) }), `branch ${i} ${field}`);
  return <Group label="Paths" help="Read from the top. The first one that is true is taken.">
    <ol class="se-branches">{list.map((b, i) => <li key={i} class="se-branch">
      <div class="se-branch-head"><strong>If {i + 1}</strong><span>
        <button type="button" class="btn ghost small" disabled={!i} aria-label={`Move condition ${i + 1} up`} onClick={() => onChange(moveBranch(spec, n.id, i, -1), 'move')}>↑</button>
        <button type="button" class="btn ghost small" disabled={i === list.length - 1} aria-label={`Move condition ${i + 1} down`} onClick={() => onChange(moveBranch(spec, n.id, i, 1), 'move')}>↓</button>
        <button type="button" class="btn ghost small" disabled={list.length < 2} aria-label={`Remove condition ${i + 1}`} onClick={() => onChange(patch(spec, n.id, { branches: list.filter((_, j) => j !== i) }), 'branch-')}>✕</button></span></div>
      <Condition label={`Condition ${i + 1}`} value={b.when} fields={fields} onValue={(v) => put(i, { when: v || '' }, 'when')} />
      <div class="se-next"><Row label="Go to"><Pick label={`Condition ${i + 1} goes to`} value={b.next} options={steps} onValue={(v) => v && put(i, { next: v }, 'next')} /></Row>
        <button type="button" class="btn" onClick={() => onInsert(n.id, `branch:${i}`)}>Add a step here</button></div>
    </li>)}</ol>
    <p class="se-links"><button type="button" class="linkish" onClick={() => onChange(patch(spec, n.id, { branches: [...list, { when: '', next: n.otherwise || steps[0]?.[0] }] }), 'branch+')}>Add a condition</button></p>
    <div class="se-next"><Row label="Otherwise go to"><Pick value={n.otherwise} options={steps} onValue={(v) => v && onChange(patch(spec, n.id, { otherwise: v }), 'otherwise')} /></Row>
      <button type="button" class="btn" onClick={() => onInsert(n.id, 'otherwise')}>Add a step here</button></div>
  </Group>;
}

function Plan({ spec, n, parts, fields, roles, set }: {
  spec: Spec; n: SpecNode; parts: Parts; fields: string[]; roles: string[]; set: (field: string, v: unknown) => void;
}) {
  const allow = (n.allow || {}) as { tools?: PlanTool[]; [k: string]: unknown };
  const limits = (n.limits || {}) as { maxSteps?: number; maxPlanAttempts?: number; timeout?: string };
  const check = (n.approvePlan || {}) as { role?: string; when?: string };
  const agent = parts.agents.find((a) => a.name === n.agent);
  const used = allow.tools || [];
  const setTools = (tools: PlanTool[]) => set('allow', { ...allow, tools });
  const put = (name: string, t: Partial<PlanTool>) => setTools(used.map((x) => (x.tool === name ? clean({ ...x, ...t }) : x)));
  // A tool the spec allows but this application does not have stays on the list, so it can be taken off.
  const names = [...parts.tools.map((t) => t.name), ...used.map((t) => t.tool).filter((t) => !parts.tools.some((x) => x.name === t))];
  return <>
    <Row label="Agent that plans" help={agent?.description}><Pick value={n.agent as string | undefined} options={parts.agents.map((a) => [a.name, a.name])} onValue={(v) => set('agent', v)} /></Row>
    <Row label="Goal"><Text area value={n.goal as string | undefined} onValue={(v) => set('goal', v)} /></Row>
    <Group label="Tools it may use">{names.map((name) => {
      const t = used.find((x) => x.tool === name);
      const known = parts.tools.find((x) => x.name === name);
      return <div class="se-tool" key={name}>
        <label class="se-check"><input type="checkbox" checked={!!t} onChange={() => setTools(t ? used.filter((x) => x.tool !== name) : [...used, { tool: name }])} />
          <span><strong>{name}</strong>{known ? known.description && <span class="sf-help"> {known.description}</span> : <span class="sf-err"> not found</span>}</span></label>
        {t && <div class="se-under">
          <Row label="Ask first (role)"><Text label={`${name}: role to ask first`} placeholder="Nobody" value={t.approval?.role} options={roles}
            onValue={(role) => put(name, { approval: role.trim() ? { ...t.approval, role } : undefined })} /></Row>
          {t.approval && <><p class="se-sub">Only when</p><Condition label={`${name}: ask only when`} value={t.approval.when} fields={[...(known?.inputs || []).map((i) => `args.${i.name}`), ...fields]}
            onValue={(when) => put(name, { approval: clean({ ...t.approval, when }) })} /></>}
          <Row label="To undo it"><Pick label={`${name}: tool that undoes it`} value={t.compensate} none="Nothing" options={parts.tools.filter((x) => x.name !== name).map((x) => [x.name, x.name])}
            onValue={(compensate) => put(name, { compensate })} /></Row>
        </div>}
      </div>;
    })}</Group>
    <Group label="Limits on the plan"><div class="se-pair">
      <Row label="Steps at most"><Num label="Steps at most" value={limits.maxSteps} onValue={(v) => set('limits', some({ ...limits, maxSteps: v }))} /></Row>
      <Row label="Attempts at a plan"><Num label="Attempts at a plan" value={limits.maxPlanAttempts} onValue={(v) => set('limits', some({ ...limits, maxPlanAttempts: v }))} /></Row>
      <Row label="Finish within"><Duration label="Finish the plan within" value={limits.timeout} onValue={(v) => set('limits', some({ ...limits, timeout: v }))} /></Row>
    </div>
    <Row label="Who approves the plan (role)"><Text placeholder="Nobody" value={check.role} options={rolesOf(spec, parts)} onValue={(role) => set('approvePlan', role.trim() ? { ...check, role } : undefined)} /></Row>
    {check.role && <><p class="se-sub">Only when</p><Condition label="Approve the plan only when" value={check.when} fields={fields} onValue={(when) => set('approvePlan', clean({ ...check, when }))} /></>}
    </Group>
  </>;
}

/** Picks what kind of step to add, on the line the person chose. */
export function AddStep({ where, undo, onAdd, onCancel }: { where: ComponentChildren; undo: boolean; onAdd: (type: string, name: string) => void; onCancel: () => void }) {
  const types = undo ? TYPES.filter((t) => ['tool', 'agent', 'external'].includes(t.type)) : TYPES;
  return <form class="se-form" onSubmit={(e) => {
    e.preventDefault();
    const type = (e as SubmitEvent).submitter?.getAttribute('value') || types[0].type;
    const name = String(new FormData(e.currentTarget as HTMLFormElement).get('name') || '').trim();
    onAdd(type, name || types.find((t) => t.type === type)!.label);
  }}>
    <p class="hint">{where}</p>
    <Row label="Name of the step" help="Its id is made from this name and stays the same if you rename it later.">
      <input id="se-name" name="name" autocomplete="off" placeholder="Check the photos" onKeyDown={(e) => {
        // Enter would pick the first kind of step; go to the list of them instead.
        if (e.key === 'Enter') { e.preventDefault(); e.currentTarget.form?.querySelector<HTMLButtonElement>('.se-type')?.focus(); }
      }} /></Row>
    <Group label="What it does"><div class="se-types">{types.map((t) => <button key={t.type} class="se-type" name="type" value={t.type}>
      <strong>{t.label}</strong><span>{t.help}</span></button>)}</div></Group>
    <div class="dlg-actions start"><button type="button" class="btn" onClick={onCancel}>Cancel</button></div>
  </form>;
}
