// Edits a workflow on its graph: click a step to change it in a form, or the + on a line to put a step there. The draft
// is checked by the server a moment after each change, and nothing is published until a person does so with a reason.
import { useEffect, useRef, useState } from 'preact/hooks';
import { api, Outcome } from './api';
import { errorsByNode, Graph, NodeMark, specDiff } from './Graph';
import { clean, insert, isSpec, label, linesTo, node, remove, Slot, Spec } from './specEdit';
import { ask, notify, Problem, useData } from './ui';
import { Row, Text } from './fields';
import { AddStep, Parts, StepForm, typeLabel } from './StepForm';

type Check = { valid: boolean; errors: string[]; warnings: string[] };
type Draft = { base: Spec; from: number; past: Spec[]; now: Spec; next: Spec[]; key: string; jumps: number };

/** Drafts not yet published, kept while the person looks at other pages. By user, since a tab can change hands. */
const drafts = new Map<string, Draft>();
export const draftKey = (user: string, id: string) => `${user}\n${id}`;
export const hasDraft = (key: string) => drafts.has(key);

export function startDraft(key: string, spec: Spec, version: number) {
  const base = clean({ ...spec, version: undefined }) as Spec;
  drafts.set(key, { base, from: version, past: [], now: base, next: [], key: '', jumps: 0 });
}

export function SpecEditor({ id, store, latest, onDone }: { id: string; store: string; latest: number; onDone: (published: boolean) => void }) {
  const { data: parts, error } = useData<Parts>('workflow-parts');
  const [draft, setDraft] = useState<Draft>(() => drafts.get(store)!);
  const [selected, setSelected] = useState<string | null>(null);
  const [adding, setAdding] = useState<{ from: string; slot: Slot } | null>(null);
  const [json, setJson] = useState<string | null>(null);
  const [check, setCheck] = useState<(Check & { of: Spec }) | null>(null);
  const [publishing, setPublishing] = useState(false);
  const panel = useRef<HTMLDivElement>(null);
  const spec = draft.now;
  const n = node(spec, selected);
  const dirty = JSON.stringify(spec) !== JSON.stringify(draft.base);

  const keep = (d: Draft) => { drafts.set(store, d); setDraft(d); };
  /** One undo step per change; typing on in the same field is one change. */
  const change = (now: Spec, key = '') => keep(key && key === draft.key
    ? { ...draft, now, next: [] } : { ...draft, past: [...draft.past.slice(-99), spec], now, next: [], key });
  const undo = () => keep({ ...draft, past: draft.past.slice(0, -1), now: draft.past[draft.past.length - 1], next: [spec, ...draft.next], key: '', jumps: draft.jumps + 1 });
  const redo = () => keep({ ...draft, past: [...draft.past, spec], now: draft.next[0], next: draft.next.slice(1), key: '', jumps: draft.jumps + 1 });

  useEffect(() => {
    let live = true;
    const t = setTimeout(async () => {
      try {
        const r = await api<Check>('workflows/validate', { spec });
        if (live) setCheck({ ...r, of: spec });
      } catch (e: any) { if (live) setCheck({ valid: false, errors: [`The draft could not be checked: ${e.message}`], warnings: [], of: spec }); }
    }, 350);
    return () => { live = false; clearTimeout(t); };
  }, [spec]);

  useEffect(() => {
    if (!dirty) return;
    const stop = (e: BeforeUnloadEvent) => e.preventDefault();
    addEventListener('beforeunload', stop);
    return () => removeEventListener('beforeunload', stop);
  }, [dirty]);

  const toForm = () => {
    panel.current?.querySelector<HTMLInputElement>('#se-name')?.focus();
    panel.current?.querySelector('h3')?.scrollIntoView({ block: 'nearest' });
  };
  const select = (to: string | null, focus = false) => {
    setSelected(to); setAdding(null);
    setTimeout(() => {
      if (to) document.getElementById(`step-${to}`)?.scrollIntoView({ block: 'nearest', inline: 'center' });
      if (focus) toForm();
    });
  };
  const startAdding = (from: string, slot: Slot) => {
    setAdding({ from, slot }); setJson(null);
    setTimeout(toForm);
  };
  const add = (type: string, name: string) => {
    const r = insert(spec, adding!.from, adding!.slot, type, name);
    change(r.spec);
    select(r.id, true);
  };
  const drop = () => {
    if (!n) return;
    const r = remove(spec, n.id);
    if ('problem' in r) { notify(r.problem, 'bad'); return; }
    const to = linesTo(spec, n.id).map((l) => l.from).find((x) => x && node(r.spec, x)) || null;
    change(r.spec);
    select(to);
    notify(`Removed ${label(n)}${r.also.length ? ` and ${r.also.map((x) => label(node(spec, x)!)).join(', ')}` : ''}. Undo brings it back.`);
  };
  const discard = async () => {
    if (dirty && !await ask({ title: 'Discard the changes?', confirm: 'Discard', tone: 'bad', reason: 'none', body: <p>The new version is not published, and these changes are lost.</p> })) return;
    drafts.delete(store); onDone(false);
  };
  const behind = (v: number) => `You started from version ${draft.from}, and version ${v} is the newest. Publishing this draft leaves out what changed since.`;
  const publish = async () => {
    // The page may not have heard of a version someone else published while this one was edited.
    let newest: number;
    try { newest = (await api<{ latest: number }>(`workflows/${encodeURIComponent(id)}`)).latest; } catch (e: any) { notify(e.message, 'bad'); return; }
    const r = await ask({ title: `Publish ${id} as version ${newest + 1}`, confirm: 'Publish', reason: 'required',
      body: <>{newest > draft.from && <p class="bad-text">{behind(newest)}</p>}{diff.changes.length > 0
        ? <ul class="diff-lines">{diff.changes.map((c) => <li key={c}>{c}</li>)}</ul> : !dirty && <p>This is version {draft.from} again, unchanged.</p>}<p>New instances run the new version. Instances already running keep the version they started with.</p></> });
    if (!r) return;
    setPublishing(true);
    try {
      const o = await api<Outcome>('workflows/publish', { spec, reason: r.reason });
      notify(o.done ? `Published version ${(o.after as any)?.version ?? newest + 1}` : o.message, o.done ? 'ok' : 'bad');
      if (o.done) { drafts.delete(store); onDone(true); return; }
      const v = (o.after as any)?.validation;
      if (v) setCheck({ ...v, of: spec });
    } catch (e: any) { notify(e.message, 'bad'); }
    setPublishing(false);
  };

  if (error) return <section class="block"><Problem error={error} /></section>;
  if (!parts) return <section class="block"><p class="loading">Reading what steps can use</p></section>;

  const diff = specDiff(draft.base, spec);
  const found = check ? errorsByNode(check.errors, spec) : { marks: {}, general: [] };
  const marks: Record<string, NodeMark> = {};
  for (const x of spec.nodes) marks[x.id] = { ...diff.marks[x.id], ...found.marks[x.id] };
  const badText = json !== null && !readSpec(json).spec;
  const current = check?.of === spec;
  const name = (x: string) => label(node(spec, x) || { id: x, type: '' });
  const where = adding && (adding.slot === 'start' ? 'It becomes the first step.' : adding.slot === 'compensate' ? `It undoes ${name(adding.from)} if the workflow fails later on.`
    : `It goes after ${name(adding.from)}${adding.slot.startsWith('branch:') ? `, on condition ${Number(adding.slot.slice(7)) + 1}` : adding.slot === 'otherwise' ? ', when no condition is true' : adding.slot === 'onError' ? ', when that fails' : ''}.`);

  return <section class="block spec-editor">
    <div class="block-head"><h2>New version</h2>
      <span class="se-tools">
        <button class="btn" onClick={undo} disabled={!draft.past.length || badText}>Undo</button>
        <button class="btn" onClick={redo} disabled={!draft.next.length || badText}>Redo</button>
        <button class="btn" aria-pressed={json !== null} disabled={badText} onClick={() => { setAdding(null); setJson(json === null ? JSON.stringify(spec, null, 2) : null); }}>{json === null ? 'Edit as JSON' : 'Edit as forms'}</button>
      </span></div>
    <p class="hint">Click a step to change it, or a + to add a step on that line.</p>
    {latest > draft.from && <p class="state warn">{behind(latest)}</p>}
    <Graph spec={spec} marks={marks} selected={adding ? null : selected} onSelect={(x) => { setJson(null); select(x); }} onInsert={startAdding} inserting={adding} label="Steps of the new version" />
    <div class="se-layout">
      <div ref={panel} class="se-panel">
        {json !== null ? <>
          <textarea class="spec-edit" rows={22} spellcheck={false} value={json} aria-label="The new version, as JSON" onInput={(e) => {
            const t = (e.target as HTMLTextAreaElement).value;
            setJson(t);
            const r = readSpec(t);
            if (r.spec) change(r.spec, 'json');
          }} />
          {badText && <p class="sf-err">{readSpec(json).problem}</p>}
        </> : adding ? <><h3>Add a step</h3><AddStep key={`${adding.from} ${adding.slot}`} where={where} undo={adding.slot === 'compensate'} onAdd={add} onCancel={() => select(selected)} /></>
          : n ? <>
            <div class="se-title"><h3>{label(n)}</h3><span class="hint">{typeLabel(n.type)}</span><span class="se-tools">
              {spec.start !== n.id && !['join', 'end', 'fail'].includes(n.type) && <button class="btn" onClick={() => change({ ...spec, start: n.id })}>Start here</button>}
              <button class="btn danger" onClick={drop}>Remove</button></span></div>
            {found.marks[n.id]?.errors && <ul class="problems">{found.marks[n.id].errors!.map((e) => <li key={e}>{e}</li>)}</ul>}
            {/* A new form after undo or redo, so that no field keeps showing what was typed before. */}
            <StepForm key={`${n.id} ${draft.jumps}`} spec={spec} n={n} parts={parts} onChange={(s, field) => change(s, `${n.id} ${field}`)} onInsert={startAdding} />
          </> : <><h3>The workflow</h3><div class="se-form" key={draft.jumps}>
            <Row label="Name"><Text value={spec.name} placeholder={spec.id} onValue={(v) => change(clean({ ...spec, name: v.trim() ? v : undefined }) as Spec, 'name')} /></Row>
            <Row label="Description"><Text area value={spec.description} onValue={(v) => change(clean({ ...spec, description: v.trim() ? v : undefined }) as Spec, 'description')} /></Row>
          </div></>}
      </div>
      <div class="se-side">
        <h3>Check</h3>
        <div aria-live="polite">{badText ? <p class="hint">Waiting for valid text.</p> : !check || !current ? <p class="hint">Checking…</p>
          : check.valid ? <p class="state ok">✓ Ready to publish</p> : <p class="state bad">✕ {check.errors.length} problem{check.errors.length > 1 ? 's' : ''} to fix</p>}</div>
        {check && !check.valid && <ul class="problems">{Object.entries(found.marks).flatMap(([x, m]) => (m.errors || []).map((e) => <li key={x + e}>
          <button class="linkish" onClick={() => { setJson(null); select(x); }}>{name(x)}</button>: {e}</li>))}
          {found.general.map((e) => <li key={e}>{e}</li>)}</ul>}
        {check && check.warnings.length > 0 && <ul class="diff-lines">{check.warnings.map((w) => <li key={w}>{w}</li>)}</ul>}
        <h3>Changes from version {draft.from}</h3>
        {diff.changes.length ? <ul class="diff-lines">{diff.changes.map((c) => <li key={c}>{c}</li>)}</ul> : <p class="hint">None yet.</p>}
        <div class="dlg-actions start">
          <button class="btn primary" onClick={publish} disabled={(!dirty && draft.from >= latest) || badText || !current || !check?.valid || publishing}>Publish</button>
          <button class="btn" onClick={discard}>Discard</button>
        </div>
      </div>
    </div>
  </section>;
}

function readSpec(text: string): { spec?: Spec; problem?: string } {
  try {
    const x: unknown = JSON.parse(text);
    return isSpec(x) ? { spec: x } : { problem: 'A spec needs "start" and a list of "nodes", each with an "id" and a "type".' };
  } catch { return { problem: 'This is not valid JSON yet.' }; }
}
