// The approvals inbox. A list on the left and the selected approval on the right; one column on a phone.
// Keys: j and k move, a approves, r rejects (a reason is required), e edits and approves, d delegates, c claims,
// x selects for bulk approval. New items are marked and added at the end; the list never reorders under you.
import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { api, Outcome } from '../api';
import { go, link } from '../router';
import { PageHead, PageProps } from '../Shell';
import { SchemaForm } from '../SchemaForm';
import { ago, ask, clock, Empty, inField, Json, notify, Problem, timeLeft, useData, useTick } from '../ui';

type Item = {
  id: string; kind: string; title: string; role: string; source?: string; subjectId?: string; createdAt: string;
  deadline?: string; assignee?: string; claimedBy?: string; agentType?: string; tool?: string; amount?: string;
  ruleKey?: string; decisions: string[]; mayDecide: boolean; args?: Record<string, unknown>; summary?: string;
};
type Detail = Item & {
  open: boolean; closedBy?: string; delegate?: string; toolDescription?: string; why: string; autonomy?: string;
  effects: Record<string, string>; payloadsShown: boolean; reason?: string; sessionId?: string;
  inputSchema?: any; dataUsed?: { tool: string; result: unknown }[]; details?: unknown;
  may: { decide: boolean; delegate: boolean; reassign: boolean };
};
type Stamp = { word: string; by: string; at: string; tone: 'ok' | 'bad' | 'muted' };

const WORD: Record<string, string> = { APPROVE: 'Approve', EDIT_AND_APPROVE: 'Edit and approve', REJECT: 'Reject', PERFORMED: 'Done it', COMPLETE: 'Complete' };
const PAST: Record<string, string> = { APPROVE: 'Approved', EDIT_AND_APPROVE: 'Approved with edits', REJECT: 'Rejected', PERFORMED: 'Marked done', COMPLETE: 'Completed' };

export function Approvals({ me, route }: PageProps) {
  useTick();
  const view = route.query.get('view') === 'all' ? 'all' : 'mine';
  const selectedId = route.parts[0] || null;
  const agent = route.query.get('agent');
  const q = [view === 'all' ? 'view=all' : '', agent ? `agent=${encodeURIComponent(agent)}` : ''].filter(Boolean).join('&');
  const { data, error, reload } = useData<{ items: Item[] }>(`approvals?view=${view}`, ['approvals'], [view]);
  // Stable order: items keep their place; new ones go at the end and are marked until you look at them.
  const order = useRef<string[]>([]);
  const firstLoad = useRef(true);
  const [fresh, setFresh] = useState<Set<string>>(new Set());
  const [stamps, setStamps] = useState<Record<string, Stamp>>({});
  const [picked, setPicked] = useState<Set<string>>(new Set());
  const known = useRef<Record<string, Item>>({});
  useEffect(() => { order.current = []; firstLoad.current = true; known.current = {}; setStamps({}); setPicked(new Set()); }, [view]);
  const items = useMemo(() => {
    if (!data) return [] as Item[];
    const byId: Record<string, Item> = {};
    const list = agent ? data.items.filter((it) => it.agentType === agent) : data.items;
    for (const it of list) byId[it.id] = it;
    const added: string[] = [];
    for (const it of list) if (!order.current.includes(it.id)) { order.current.push(it.id); added.push(it.id); }
    if (!firstLoad.current && added.length) setFresh((f) => new Set([...f, ...added]));
    firstLoad.current = false;
    for (const it of list) known.current[it.id] = it;
    // Gone from the server: keep it in place when it was decided here or is selected, else drop it.
    order.current = order.current.filter((id) => byId[id] || stamps[id] || id === selectedId);
    return order.current.map((id) => byId[id] || known.current[id]).filter(Boolean);
  }, [data, stamps, selectedId, agent]);
  const index = items.findIndex((x) => x.id === selectedId);
  const select = (id: string | null) => {
    go(id ? `approvals/${encodeURIComponent(id)}${q ? '?' + q : ''}` : `approvals${q ? '?' + q : ''}`);
    if (id) setFresh((f) => { const n = new Set(f); n.delete(id); return n; });
  };
  const next = () => {
    const after = items.slice(index + 1).find((x) => !stamps[x.id]) || items.find((x) => !stamps[x.id] && x.id !== selectedId);
    select(after ? after.id : null);
  };
  const stamp = (id: string, s: Stamp) => setStamps((m) => ({ ...m, [id]: s }));

  const pickedItems = items.filter((x) => picked.has(x.id) && !stamps[x.id]);
  const sameRule = pickedItems.length > 1 && pickedItems.every((x) => x.ruleKey && x.ruleKey === pickedItems[0].ruleKey && x.decisions.includes('APPROVE'));
  const bulkApprove = async () => {
    const r = await ask({ title: `Approve ${pickedItems.length} calls to ${pickedItems[0].tool}`, confirm: `Approve all ${pickedItems.length}`,
      tone: 'ok', reason: 'optional', body: <table class="bulk-preview"><tbody>
        {pickedItems.map((x) => <tr key={x.id}><td>{label(x)}</td><td class="mono">{x.summary || JSON.stringify(x.args || {})}</td></tr>)}
      </tbody></table> });
    if (!r) return;
    try {
      const out = await api<{ done: number; failed: number; results: { id: string; done: boolean; message: string }[] }>('approvals/bulk',
        { ids: pickedItems.map((x) => x.id), decision: 'APPROVE', note: r.reason || undefined });
      for (const res of out.results) if (res.done) stamp(res.id, { word: 'Approved', by: me.name, at: new Date().toISOString(), tone: 'ok' });
      notify(out.failed ? `${out.done} approved; ${out.failed} could not be: ${out.results.find((x) => !x.done)?.message}` : `${out.done} approved`, out.failed ? 'bad' : 'ok');
      setPicked(new Set());
    } catch (e: any) { notify(e.message, 'bad'); }
  };

  // List keys. The detail pane adds its own for a, r, e, d and c.
  useEffect(() => {
    const on = (e: KeyboardEvent) => {
      if (inField(e) || e.metaKey || e.ctrlKey || e.altKey) return;
      if (e.key === 'j' || e.key === 'k') {
        e.preventDefault();
        const n = index < 0 ? 0 : Math.max(0, Math.min(items.length - 1, index + (e.key === 'j' ? 1 : -1)));
        if (items[n]) { select(items[n].id); document.getElementById(`ap-${n}`)?.scrollIntoView({ block: 'nearest' }); }
      } else if (e.key === 'x' && selectedId) {
        e.preventDefault();
        setPicked((p) => { const s = new Set(p); s.has(selectedId) ? s.delete(selectedId) : s.add(selectedId); return s; });
      } else if (e.key === 'Escape' && selectedId) { select(null); }
    };
    window.addEventListener('keydown', on);
    return () => window.removeEventListener('keydown', on);
  }, [items, index, selectedId]);

  return <section class={`page inbox${selectedId ? ' has-detail' : ''}`}>
    <div class="inbox-list">
      <PageHead title="Approvals">
        <div class="seg" role="group" aria-label="Show">
          <a href="#/approvals" aria-pressed={view === 'mine'} class="seg-btn">For you</a>
          <a href="#/approvals?view=all" aria-pressed={view === 'all'} class="seg-btn">Everything you can see</a>
        </div>
      </PageHead>
      {agent && <p class="hint">Showing approvals asked by {agent}. <a href={view === 'all' ? '#/approvals?view=all' : '#/approvals'}>Show every agent's</a></p>}
      <Problem error={error} />
      {pickedItems.length > 0 && <div class="bulkbar" role="region" aria-label="Selected">
        <span>{pickedItems.length} selected</span>
        {sameRule ? <button class="btn primary" onClick={bulkApprove}>Approve {pickedItems.length}</button>
          : <span class="hint">{pickedItems.length === 1 ? 'Select more with x to approve them together.'
            : 'Only calls to the same tool, asked by the same rule, can be approved together.'}</span>}
        <button class="btn ghost" onClick={() => setPicked(new Set())}>Clear</button>
      </div>}
      {data && items.length === 0 && <Empty>{view === 'mine' ? 'Nothing is waiting for you. New approvals appear here as agents ask.' : 'No open approvals or tasks.'}</Empty>}
      <ol class="ap-list" aria-label="Approvals, oldest first">
        {items.map((it, n) => {
          const left = timeLeft(it.deadline);
          const s = stamps[it.id];
          return <li key={it.id} id={`ap-${n}`} class={`ap${it.id === selectedId ? ' sel' : ''}${s ? ' decided' : ''}`}>
            <input type="checkbox" aria-label={`Select ${label(it)}`} checked={picked.has(it.id)} disabled={!!s || !it.mayDecide}
              onChange={() => setPicked((p) => { const x = new Set(p); x.has(it.id) ? x.delete(it.id) : x.add(it.id); return x; })} />
            <a href={link('approvals', it.id) + (view === 'all' ? '?view=all' : '')} aria-current={it.id === selectedId ? 'true' : undefined}
              onClick={() => setFresh((f) => { const z = new Set(f); z.delete(it.id); return z; })}>
              <span class="ap-title">{label(it)}{fresh.has(it.id) && <span class="tag new">new</span>}</span>
              <span class="ap-sub">{it.agentType ? `${it.agentType}, ${it.summary || it.role + ' inbox'}` : it.summary || it.role + ' inbox'}</span>
              <span class="ap-meta">
                {s ? <span class={`seal-mini ${s.tone}`}>{s.word}</span> : <>
                  {it.claimedBy && <span>claimed by {it.claimedBy.replace(/^person:/, '')}</span>}
                  <span>{ago(it.createdAt)}</span>
                  {left && <span class={left.urgent ? 'urgent' : ''}>{left.text}</span>}
                </>}
              </span>
            </a>
            {it.amount && <span class="ap-amount">{it.amount}</span>}
          </li>;
        })}
      </ol>
      <p class="keys-hint">j and k move, a approve, r reject, e edit, d delegate, c claim, x select</p>
    </div>
    <div class="inbox-detail">
      {selectedId ? <ApprovalDetail key={selectedId} id={selectedId} me={me} stamp={stamps[selectedId]}
        onBack={() => select(null)}
        onDecided={(s) => { stamp(selectedId, s); setTimeout(next, 500); reload(); }} />
        : <Empty>Pick an approval to see what the agent wants to do and why it asked.</Empty>}
    </div>
  </section>;
}

function ApprovalDetail({ id, me, stamp, onBack, onDecided }: { id: string; me: PageProps['me']; stamp?: Stamp;
  onBack: () => void; onDecided: (s: Stamp) => void }) {
  const { data: d, error, reload } = useData<Detail>(`approvals/${encodeURIComponent(id)}`, ['approvals']);
  const [editing, setEditing] = useState(false);
  const [edits, setEdits] = useState<Record<string, unknown> | null>(null);
  const [valid, setValid] = useState(true);
  const [busy, setBusy] = useState(false);
  const head = useRef<HTMLHeadingElement>(null);
  useEffect(() => { head.current?.focus(); }, [d?.id]);

  const decide = async (decision: string) => {
    if (!d || busy) return;
    let note: string | undefined;
    if (decision === 'REJECT') {
      const r = await ask({ title: `Reject ${label(d)}?`, body: <p>{d.effects.REJECT}</p>, confirm: 'Reject', tone: 'bad', reason: 'required',
        reasonLabel: 'Reason (the agent sees it, and it goes in the audit log)' });
      if (!r) return;
      note = r.reason;
    }
    if (decision === 'EDIT_AND_APPROVE' && (!edits || !valid)) return;
    setBusy(true);
    try {
      const o = await api<Outcome>(`approvals/${encodeURIComponent(id)}/decide`, { decision, note, edits: decision === 'EDIT_AND_APPROVE' ? edits : undefined });
      if (!o.done) { notify(o.message, 'bad'); reload(); return; }
      notify(`${PAST[decision] || 'Decided'}: ${label(d)}`);
      onDecided({ word: PAST[decision] || 'Decided', by: me.name, at: new Date().toISOString(), tone: decision === 'REJECT' ? 'bad' : 'ok' });
    } catch (e: any) { notify(e.message, 'bad'); }
    finally { setBusy(false); }
  };
  const claim = async () => {
    try { const o = await api<Outcome>(`approvals/${encodeURIComponent(id)}/claim`, {}); notify(o.done ? 'Claimed. Others see that you have it.' : o.message, o.done ? 'ok' : 'bad'); reload(); }
    catch (e: any) { notify(e.message, 'bad'); }
  };
  const delegate = async () => {
    const r = await ask({ title: 'Delegate to someone else', confirm: 'Delegate', reason: 'optional',
      field: { label: 'Person (for example person:asha)', placeholder: 'person:' } });
    if (!r) return;
    try { const o = await api<Outcome>(`approvals/${encodeURIComponent(id)}/delegate`, { to: r.field, reason: r.reason || undefined });
      notify(o.done ? `Delegated to ${r.field}` : o.message, o.done ? 'ok' : 'bad');
      if (o.done) onDecided({ word: `Delegated to ${r.field.replace(/^person:/, '')}`, by: me.name, at: new Date().toISOString(), tone: 'muted' });
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  const startEdit = () => { if (d?.decisions.includes('EDIT_AND_APPROVE')) { setEditing(true); setEdits({ ...(d.args || {}) }); } };

  useEffect(() => {
    const on = (e: KeyboardEvent) => {
      if (!d || stamp || !d.open || inField(e) || e.metaKey || e.ctrlKey || e.altKey) return;
      const k = e.key;
      if (k === 'a' && d.may.decide) { e.preventDefault(); decide(editing ? 'EDIT_AND_APPROVE' : d.decisions.includes('APPROVE') ? 'APPROVE' : d.decisions[0]); }
      else if (k === 'r' && d.may.decide && d.decisions.includes('REJECT')) { e.preventDefault(); decide('REJECT'); }
      else if (k === 'e' && d.may.decide) { e.preventDefault(); startEdit(); }
      else if (k === 'd' && d.may.delegate) { e.preventDefault(); delegate(); }
      else if (k === 'c' && d.may.decide && !d.claimedBy) { e.preventDefault(); claim(); }
    };
    window.addEventListener('keydown', on);
    return () => window.removeEventListener('keydown', on);
  });

  if (error) return <div class="detail"><button class="btn ghost back" onClick={onBack}>Back to the list</button><Problem error={error} /></div>;
  if (!d) return <div class="detail"><p class="loading">Opening</p></div>;
  const left = timeLeft(d.deadline);
  const decided = stamp || (!d.open ? { word: 'Closed', by: d.closedBy || 'someone', at: '', tone: 'muted' as const } : null);
  const verbs = d.decisions.filter((x) => x !== 'EDIT_AND_APPROVE');
  return <article class="detail" aria-labelledby="ap-h">
    <button class="btn ghost back" onClick={onBack}>Back to the list</button>
    <h2 id="ap-h" ref={head} tabIndex={-1}>{sentence(d)}</h2>
    <p class="sub">
      {d.agentType && <>Asked by <a href={link('agents', d.agentType)}>{d.agentType}</a>{d.sessionId && <> in session {d.sessionId}</>}. </>}
      Waiting in the {d.role} inbox since {clock(d.createdAt)}{left && <>, <span class={left.urgent ? 'urgent' : ''}>{left.text} before it escalates</span></>}.
      {d.claimedBy && <> Claimed by <b>{d.claimedBy.replace(/^person:/, '')}</b>.</>}
    </p>
    {decided && <div class={`seal ${decided.tone}`} role="status">
      <span class="seal-word">{decided.word}</span>
      <span class="seal-by">by {decided.by}{decided.at && <>, {clock(decided.at)}</>}</span>
    </div>}
    <section class="why"><h3>Why you are asked</h3><p>{d.why}</p>
      {d.autonomy && <p class="hint">{d.agentType} runs at {d.autonomy.toLowerCase()} autonomy.</p>}</section>
    {!d.payloadsShown && <p class="hint">This console does not show arguments or results.</p>}
    {d.payloadsShown && d.args && !editing && <section><h3>{d.tool ? `Arguments for ${d.tool}` : 'Details'}</h3>
      <dl class="args">{Object.entries(d.args).map(([k, v]) => <div key={k}><dt>{k}</dt>
        <dd>{typeof v === 'object' ? <Json value={v} /> : String(v)}</dd></div>)}</dl>
      {d.toolDescription && <p class="hint">{d.tool}: {d.toolDescription}</p>}
    </section>}
    {editing && d.args && <section><h3>Edit the arguments</h3>
      <SchemaForm schema={d.inputSchema} value={d.args} onChange={(v, ok) => { setEdits(v); setValid(ok); }} /></section>}
    {d.payloadsShown && d.reason && <section><h3>What the agent said</h3><blockquote>{d.reason}</blockquote></section>}
    {d.dataUsed && d.dataUsed.length > 0 && <details class="used"><summary>Data the agent used: {d.dataUsed.map((x) => x.tool).join(', ')}</summary>
      {d.dataUsed.map((x, n) => <div key={n}><h4>{x.tool}</h4><Json value={x.result} /></div>)}</details>}
    {!d.payloadsShown || d.args ? null : <Json value={d.details} />}
    {d.open && !stamp && <div class="decide" role="group" aria-label="Decide">
      {!d.may.decide && <p class="hint">You can see this, but deciding it needs an approver role for the {d.role} inbox{d.amount ? ` up to ${d.amount}` : ''}.</p>}
      {d.may.decide && <>
        <div class="decide-buttons">
          {editing
            ? <><button class="btn primary" disabled={busy || !valid} onClick={() => decide('EDIT_AND_APPROVE')}>Approve with these edits <kbd>a</kbd></button>
                <button class="btn" onClick={() => setEditing(false)}>Cancel the edit</button></>
            : verbs.map((v) => <button key={v} class={`btn ${v === 'REJECT' ? 'danger' : 'primary'}`} disabled={busy} onClick={() => decide(v)}>
                {WORD[v] || v}{v === 'APPROVE' && <kbd>a</kbd>}{v === 'REJECT' && <kbd>r</kbd>}</button>)}
          {!editing && d.decisions.includes('EDIT_AND_APPROVE') && <button class="btn" onClick={startEdit}>Edit and approve <kbd>e</kbd></button>}
          {d.may.delegate && <button class="btn ghost" onClick={delegate}>Delegate <kbd>d</kbd></button>}
          {!d.claimedBy && <button class="btn ghost" onClick={claim}>Claim <kbd>c</kbd></button>}
        </div>
        <dl class="effects">{(editing ? ['EDIT_AND_APPROVE'] : verbs).filter((v) => d.effects[v]).map((v) => <div key={v}>
          <dt>{WORD[v] || v}</dt><dd>{d.effects[v]}</dd></div>)}</dl>
      </>}
    </div>}
  </article>;
}

/** What the agent wants to do, in words. */
function sentence(d: Detail): string {
  if (d.kind === 'APPROVAL' && d.tool) return `${d.agentType || 'An agent'} wants to call ${d.tool}${d.amount ? ` for ${d.amount}` : ''}`;
  if (d.kind === 'PROPOSAL' && d.tool) return `${d.agentType || 'An agent'} proposes ${d.tool}${d.amount ? ` for ${d.amount}` : ''}; a person carries it out`;
  if (d.kind === 'OUTCOME_UNKNOWN' && d.tool) return `Did ${d.tool} take effect? The node stopped while it ran`;
  return d.title;
}

/** A task's short name: the tool and amount for an agent's call, else its title. */
function label(it: Item): string {
  if ((it.kind === 'APPROVAL' || it.kind === 'PROPOSAL' || it.kind === 'OUTCOME_UNKNOWN') && it.tool) {
    return `${it.kind === 'PROPOSAL' ? 'Proposed ' : ''}${it.tool}${it.amount ? ` for ${it.amount}` : ''}`;
  }
  return it.title;
}
