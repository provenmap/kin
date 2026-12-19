// Workflows: instances by workflow, status, age and subject; one instance with its graph and the controls to cancel,
// retry or skip a step and reassign a task; and specs, with versions compared on the graph and publishing that
// checks the spec first.
import { useEffect, useMemo, useState } from 'preact/hooks';
import { api, Outcome } from '../api';
import { go, link } from '../router';
import { PageHead, PageProps } from '../Shell';
import { ago, ask, clock, Empty, notify, Problem, State, useData, useTick } from '../ui';
import { errorsByNode, Graph, NodeMark, Spec, specDiff } from '../Graph';

type Inst = { id: string; workflowId: string; status: string; step?: string; subjectId?: string; startedAt?: string; lastAt?: string;
  finishedAt?: string; failure?: string; startedBy?: string };
type Wf = { id: string; latest?: number; name?: string; description?: string; running: number; failed24h: number; completed24h: number };

const STATUSES: [string, string][] = [['', 'Any status'], ['RUNNING', 'Running'], ['STUCK', 'No progress for 30 min'], ['FAILED', 'Failed'],
  ['COMPENSATING', 'Undoing'], ['COMPLETED', 'Completed'], ['CANCELLED', 'Cancelled']];
const AGES: [string, string][] = [['', 'Started any time'], ['newer:1', 'In the last hour'], ['newer:24', 'In the last 24 hours'],
  ['older:24', 'More than 24 hours ago'], ['older:168', 'More than a week ago']];

export function Workflows(props: PageProps) {
  return props.route.parts[0] ? <Instance id={props.route.parts[0]} {...props} /> : <InstanceList {...props} />;
}

function InstanceList({ route }: PageProps) {
  useTick();
  const q = route.query;
  const [subject, setSubject] = useState(q.get('subject') || '');
  const [text, setText] = useState(q.get('q') || '');
  const set = (k: string, v: string) => {
    const n = new URLSearchParams(q);
    if (v) n.set(k, v); else n.delete(k);
    go(`workflows${n.toString() ? '?' + n : ''}`);
  };
  const age = q.get('age') || '';
  const params = new URLSearchParams();
  for (const k of ['workflow', 'status', 'subject', 'q']) if (q.get(k)) params.set(k, q.get(k)!);
  if (age) { const [kind, h] = age.split(':'); params.set(kind === 'newer' ? 'newerThanHours' : 'olderThanHours', h); }
  const { data, error } = useData<{ total: number; instances: Inst[]; workflows: string[]; readModelLoaded: boolean }>(
    `instances?${params}`, ['workflows'], [params.toString()]);
  const specs = useData<{ workflows: Wf[]; mayPublish: boolean }>('workflows', ['workflows']);
  return <section class="page">
    <PageHead title="Workflows" />
    {specs.data && specs.data.workflows.length > 0 && <div class="table-wrap wf-specs"><table class="grid compact">
      <thead><tr><th scope="col">Workflow</th><th scope="col" class="num">Version</th><th scope="col" class="num">Running</th>
        <th scope="col" class="num">Failed today</th><th scope="col" class="num">Completed today</th></tr></thead>
      <tbody>{specs.data.workflows.map((w) => <tr key={w.id}>
        <th scope="row"><a href={link('specs', w.id)}>{w.name || w.id}</a>{w.name && <span class="sub-line">{w.id}</span>}</th>
        <td class="num">{w.latest ?? '–'}</td>
        <td class="num"><a href={`#/workflows?workflow=${encodeURIComponent(w.id)}&status=RUNNING`}>{w.running}</a></td>
        <td class="num">{w.failed24h ? <a href={`#/workflows?workflow=${encodeURIComponent(w.id)}&status=FAILED&age=newer:24`}>{w.failed24h}</a> : 0}</td>
        <td class="num">{w.completed24h}</td>
      </tr>)}</tbody>
    </table></div>}

    <h2 class="sec-big">Instances</h2>
    <form class="filters" onSubmit={(e) => { e.preventDefault(); set('subject', subject.trim()); }}>
      <label>Workflow <select value={q.get('workflow') || ''} onChange={(e) => set('workflow', (e.target as HTMLSelectElement).value)}>
        <option value="">Every workflow</option>
        {(data?.workflows || []).map((w) => <option key={w}>{w}</option>)}</select></label>
      <label>Status <select value={q.get('status') || ''} onChange={(e) => set('status', (e.target as HTMLSelectElement).value)}>
        {STATUSES.map(([v, l]) => <option key={v} value={v}>{l}</option>)}</select></label>
      <label>Started <select value={age} onChange={(e) => set('age', (e.target as HTMLSelectElement).value)}>
        {AGES.map(([v, l]) => <option key={v} value={v}>{l}</option>)}</select></label>
      <label>Subject <input value={subject} placeholder="Data subject id" onInput={(e) => setSubject((e.target as HTMLInputElement).value)}
        onBlur={() => set('subject', subject.trim())} /></label>
      <label>Instance id <input value={text} placeholder="Part of an id" onInput={(e) => setText((e.target as HTMLInputElement).value)}
        onBlur={() => set('q', text.trim())} onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); set('q', text.trim()); } }} /></label>
    </form>
    <Problem error={error} />
    {data && !data.instances.length && <Empty>No instances match. Change a filter above.</Empty>}
    {data && data.instances.length > 0 && <div class="table-wrap"><table class="grid">
      <caption class="hint">{data.total > data.instances.length ? `The ${data.instances.length} most recently active of ${data.total}.` : `${data.total} instance${data.total === 1 ? '' : 's'}.`}
        {!data.readModelLoaded && ' Still reading older instances from the journal.'}</caption>
      <thead><tr><th scope="col">Instance</th><th scope="col">Workflow</th><th scope="col">Status</th><th scope="col">At step</th>
        <th scope="col">Subject</th><th scope="col">Started</th><th scope="col">Last moved</th></tr></thead>
      <tbody>{data.instances.map((i) => <tr key={i.id}>
        <th scope="row"><a href={link('workflows', i.id)} class="mono">{i.id}</a></th>
        <td>{i.workflowId}</td>
        <td><State value={i.status} />{i.failure && <span class="sub-line">{i.failure.toLowerCase().replace(/_/g, ' ')}</span>}</td>
        <td>{i.step || '–'}</td>
        <td class="mono">{i.subjectId || '–'}</td>
        <td title={clock(i.startedAt)}>{ago(i.startedAt)}</td>
        <td title={clock(i.lastAt)}>{ago(i.lastAt)}</td>
      </tr>)}</tbody>
    </table></div>}
  </section>;
}

type Step = { stepKey: string; nodeId: string; type: string; branch?: string; status: string; attempt: number; startedAt?: string; finishedAt?: string; message?: string };
type Detail = {
  status: { instanceId: string; workflowId: string; version: number; status: string; active: { nodeId: string; stepKey: string; state: string; attempt: number }[];
    steps: Step[]; failureKind?: string; failure?: string; startedAt?: string; finishedAt?: string; startedBy?: string };
  spec?: Spec; subjectId?: string;
  tasks: { taskId: string; title: string; role: string; kind: string; assignee?: string; createdAt?: string; deadline?: string }[];
  may: { cancel: boolean; retry: boolean; skip: boolean; reassign: boolean };
};

const STEP_STATE: Record<string, NodeMark['state']> = {
  FINISHED: 'done', COMPLETED: 'done', FAILED: 'failed', OUTCOME_UNKNOWN: 'failed', SKIPPED: 'skipped', CANCELLED: 'cancelled',
  STARTED: 'active', RUNNING: 'active', WAITING: 'active', RETRYING: 'active',
};

const STEP_WORD: Record<string, [string, string]> = {
  STARTED: ['RUNNING', 'running'], FINISHED: ['COMPLETED', 'finished'], FAILED: ['FAILED', 'failed'], RETRYING: ['COMPENSATING', 'waiting to retry'],
  OUTCOME_UNKNOWN: ['FAILED', 'outcome unknown'], SKIPPED: ['CANCELLED', 'skipped'], CANCELLED: ['CANCELLED', 'cancelled'],
};

function Instance({ id }: { id: string } & PageProps) {
  useTick();
  const { data, error, reload } = useData<Detail>(`instances/${encodeURIComponent(id)}`, ['workflows', 'approvals'], [id]);
  const [sel, setSel] = useState<string | null>(null);
  if (error) return <section class="page"><PageHead title={id} /><Problem error={error} /><a href="#/workflows">All instances</a></section>;
  if (!data) return <section class="page"><PageHead title={id} /><p class="loading">Reading {id}</p></section>;
  const s = data.status;
  const marks: Record<string, NodeMark> = {};
  for (const st of s.steps) marks[st.nodeId] = { state: STEP_STATE[st.status.toUpperCase()] || 'active' };
  for (const a of s.active) marks[a.nodeId] = { state: 'active' };
  const finished = ['COMPLETED', 'FAILED', 'CANCELLED'].includes(s.status);
  const run = async (path: string, body: unknown, done: string) => {
    try {
      const o = await api<Outcome>(`instances/${encodeURIComponent(id)}/${path}`, body);
      notify(o.done ? done : o.message, o.done ? 'ok' : 'bad');
      reload();
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  const cancel = async () => {
    const r = await ask({ title: `Cancel ${id}`, confirm: 'Cancel the instance', tone: 'bad', reason: 'required',
      body: <p>Running steps stop, and steps that have an undo step are undone. This cannot be resumed.</p> });
    if (r) run('cancel', { reason: r.reason }, `${id} is cancelled`);
  };
  const retry = async (stepKey: string) => {
    const r = await ask({ title: `Retry ${stepKey}`, confirm: 'Retry the step', reason: 'required',
      body: <p>The step stops and starts again now as a new attempt.</p> });
    if (r) run('retry', { stepKey, reason: r.reason }, `${stepKey} started again`);
  };
  const skip = async (stepKey: string) => {
    const r = await ask({ title: `Skip ${stepKey}`, confirm: 'Skip with this output', tone: 'bad', reason: 'required',
      field: { label: 'The step\'s output, as JSON', placeholder: '{"decision": "APPROVE"}' },
      body: <p>The step stops and finishes with the output you give, as if it had produced it. Later steps read it.</p> });
    if (!r) return;
    let output: unknown;
    try { output = JSON.parse(r.field); } catch { notify('The output is not JSON', 'bad'); return; }
    run('skip', { stepKey, output, reason: r.reason }, `${stepKey} skipped`);
  };
  const reassign = async (taskId: string) => {
    const r = await ask({ title: 'Reassign the task', confirm: 'Reassign', reason: 'required',
      field: { label: 'To a person (their id) or a role (role:name)', placeholder: 'p-9 or role:returns-lead' } });
    if (!r) return;
    const body = r.field.startsWith('role:') ? { role: r.field.slice(5), reason: r.reason } : { to: r.field, reason: r.reason };
    try {
      const o = await api<Outcome>(`tasks/${encodeURIComponent(taskId)}/reassign`, body);
      notify(o.done ? 'Reassigned' : o.message, o.done ? 'ok' : 'bad');
      reload();
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  // Retry and skip act on the steps the instance is at now.
  const activeKeys = new Set(s.active.map((a) => a.stepKey));
  const actionable = (st: Step) => !finished && activeKeys.has(st.stepKey) && !['FINISHED', 'SKIPPED', 'CANCELLED'].includes(st.status.toUpperCase());
  const steps = [...s.steps].reverse();
  const shown = sel ? steps.filter((x) => x.nodeId === sel) : steps;
  return <section class="page instance">
    <PageHead title={id}>
      <State value={s.status} />
      {data.may.cancel && !finished && <button class="btn danger" onClick={cancel}>Cancel</button>}
    </PageHead>
    <dl class="facts">
      <div><dt>Workflow</dt><dd><a href={link('specs', s.workflowId)}>{s.workflowId}</a><span class="sub-line">version {s.version}</span></dd></div>
      <div><dt>Started</dt><dd>{ago(s.startedAt)}<span class="sub-line">{s.startedBy ? `by ${s.startedBy}` : clock(s.startedAt)}</span></dd></div>
      <div><dt>{finished ? 'Finished' : 'At'}</dt><dd>{finished ? ago(s.finishedAt) : s.active.map((a) => a.nodeId).join(', ') || '–'}</dd></div>
      <div><dt>Subject</dt><dd class="mono">{data.subjectId || '–'}</dd></div>
    </dl>
    {s.failure && <p class="problem">{s.failureKind ? `${s.failureKind.toLowerCase().replace(/_/g, ' ')}: ` : ''}{s.failure}</p>}
    {data.spec && <section class="block">
      <div class="block-head"><h2>Graph</h2>{sel && <button class="btn ghost" onClick={() => setSel(null)}>Show every step</button>}</div>
      <Graph spec={data.spec} marks={marks} selected={sel} onSelect={(n) => setSel(n === sel ? null : n)} label={`Steps of ${id}`} />
      <p class="hint">Choose a step to see its attempts below.</p>
    </section>}
    {data.tasks.length > 0 && <section class="block">
      <div class="block-head"><h2>Open tasks</h2></div>
      <ul class="rows">{data.tasks.map((t) => <li key={t.taskId}>
        <b>{t.title}</b><span class="meta">{t.assignee ? `held by ${t.assignee}` : `${t.role} inbox`}</span>
        <span class="meta">waiting {ago(t.createdAt).replace(' ago', '')}</span>
        {data.may.reassign && <button class="btn" onClick={() => reassign(t.taskId)}>Reassign</button>}
      </li>)}</ul>
    </section>}
    <section class="block">
      <div class="block-head"><h2>{sel ? `Attempts of ${sel}` : 'Steps'}</h2></div>
      {!shown.length ? <Empty>No step has started{sel ? ' at this node' : ''}.</Empty> : <div class="table-wrap"><table class="grid compact">
        <thead><tr><th scope="col">Step</th><th scope="col">Type</th><th scope="col">State</th><th scope="col" class="num">Attempt</th>
          <th scope="col">Started</th><th scope="col">Note</th><th scope="col"><span class="sr">Actions</span></th></tr></thead>
        <tbody>{shown.map((st) => <tr key={st.stepKey + st.attempt}>
          <th scope="row">{st.nodeId}{st.branch && <span class="sub-line">{st.branch}</span>}</th>
          <td>{st.type}</td><td><State value={STEP_WORD[st.status.toUpperCase()]?.[0] || 'RUNNING'} label={STEP_WORD[st.status.toUpperCase()]?.[1] || st.status.toLowerCase().replace(/_/g, ' ')} /></td>
          <td class="num">{st.attempt}</td><td title={clock(st.startedAt)}>{ago(st.startedAt)}</td>
          <td class="note">{st.message || ''}</td>
          <td class="actions">{actionable(st) && data.may.retry && <button class="btn" onClick={() => retry(st.stepKey)}>Retry</button>}
            {actionable(st) && data.may.skip && <button class="btn" onClick={() => skip(st.stepKey)}>Skip</button>}</td>
        </tr>)}</tbody>
      </table></div>}
    </section>
  </section>;
}

// ------------------------------------------------------------------------------------------- specs

type SpecData = { id: string; version: number; latest: number; spec: Spec; previous?: Spec; mayPublish: boolean };

export function Specs({ route }: PageProps) {
  const id = route.parts[0];
  const version = route.query.get('version');
  const { data, error } = useData<SpecData>(id ? `workflows/${encodeURIComponent(id)}${version ? '?version=' + version : ''}` : null, ['workflows'], [id, version]);
  const [draft, setDraft] = useState<string | null>(null);
  const [check, setCheck] = useState<{ valid: boolean; errors: string[]; warnings: string[] } | null>(null);
  useEffect(() => { setDraft(null); setCheck(null); }, [id]);
  const parsed = useMemo(() => { try { return draft ? JSON.parse(draft) as Spec : null; } catch { return null; } }, [draft]);
  if (!id) return <section class="page"><PageHead title="Workflow specs" /><a href="#/workflows">Workflows</a></section>;
  if (error) return <section class="page"><PageHead title={id} /><Problem error={error} /></section>;
  if (!data) return <section class="page"><PageHead title={id} /><p class="loading">Reading {id}</p></section>;
  const diff = specDiff(data.previous || null, data.spec);
  const checked = check && parsed ? errorsByNode(check.errors, parsed) : null;
  const validate = async () => {
    if (!parsed) { setCheck({ valid: false, errors: ['The draft is not JSON'], warnings: [] }); return; }
    try { setCheck(await api('workflows/validate', { spec: parsed })); } catch (e: any) { notify(e.message, 'bad'); }
  };
  const publish = async () => {
    if (!parsed) return;
    const r = await ask({ title: `Publish ${id} as version ${data.latest + 1}`, confirm: 'Publish', reason: 'required',
      body: <p>New instances run the new version. Instances already running keep the version they started with.</p> });
    if (!r) return;
    try {
      const o = await api<Outcome>('workflows/publish', { spec: parsed, reason: r.reason });
      notify(o.done ? `Published version ${data.latest + 1}` : o.message, o.done ? 'ok' : 'bad');
      if (o.done) { setDraft(null); setCheck(null); go(`specs/${encodeURIComponent(id)}`); }
      else if ((o.after as any)?.validation) setCheck((o.after as any).validation);
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  return <section class="page">
    <PageHead title={data.spec.name || id}>
      <label class="inline-select">Version <select value={String(data.version)} onChange={(e) => go(`specs/${encodeURIComponent(id)}?version=${(e.target as HTMLSelectElement).value}`)}>
        {Array.from({ length: data.latest }, (_, i) => data.latest - i).map((v) => <option key={v} value={v}>{v}{v === data.latest ? ' (newest)' : ''}</option>)}
      </select></label>
      <a class="btn" href={`#/workflows?workflow=${encodeURIComponent(id)}`}>Instances</a>
      {data.mayPublish && draft == null && <button class="btn" onClick={() => setDraft(JSON.stringify({ ...data.spec, version: undefined }, null, 2))}>Edit a new version</button>}
    </PageHead>
    <section class="block">
      <div class="block-head"><h2>Version {data.version}</h2>{data.previous && <span class="hint">compared with version {data.version - 1}</span>}</div>
      <Graph spec={data.spec} marks={diff.marks} label={`Steps of ${id} version ${data.version}`} />
      {data.previous && (diff.changes.length
        ? <ul class="diff-lines">{diff.changes.map((c) => <li key={c}>{c}</li>)}</ul>
        : <p class="hint">The same steps as version {data.version - 1}.</p>)}
    </section>
    {draft != null && <section class="block">
      <div class="block-head"><h2>New version</h2><span class="hint">Checked against the agents, tools and systems this application has.</span></div>
      <textarea class="spec-edit" rows={18} spellcheck={false} value={draft} aria-label="The new version, as JSON"
        onInput={(e) => { setDraft((e.target as HTMLTextAreaElement).value); setCheck(null); }} />
      {!parsed && <p class="sf-err">This is not valid JSON yet.</p>}
      {parsed && checked && <Graph spec={parsed} marks={checked.marks} label="Steps of the new version, with problems marked" />}
      {check && (check.valid ? <p class="state ok">✓ The spec is valid{check.warnings.length ? `, with ${check.warnings.length} warning${check.warnings.length > 1 ? 's' : ''}` : ''}.</p>
        : <ul class="problems">{check.errors.map((e) => <li key={e}>{e}</li>)}</ul>)}
      {check && check.warnings.length > 0 && <ul class="diff-lines">{check.warnings.map((w) => <li key={w}>{w}</li>)}</ul>}
      <div class="dlg-actions">
        <button class="btn" onClick={() => { setDraft(null); setCheck(null); }}>Discard</button>
        <button class="btn" onClick={validate} disabled={!draft}>Check</button>
        <button class="btn primary" onClick={publish} disabled={!parsed || !check?.valid}>Publish</button>
      </div>
    </section>}
  </section>;
}
