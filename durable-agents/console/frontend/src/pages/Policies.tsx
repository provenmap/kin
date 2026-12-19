// Policies: autonomy with a preview over the last 7 days, limits, budgets, tool and model switches. Every change
// starts as a draft in this browser, shows its diff and what it would have done, and is applied with a reason.
// History lists every version with its diff, and any version can be made current again. A change that gives agents
// more room goes to a second policy admin for review; any change can be scheduled for a later time.
import { useEffect, useMemo, useState } from 'preact/hooks';
import { api, Me, Outcome } from '../api';
import { link } from '../router';
import { PageHead, PageProps } from '../Shell';
import { ago, ask, clock, Empty, notify, Problem, useData } from '../ui';
import { ruleWords } from './Agents';

type Rule = { mode: string; condition?: string; role?: string };
type AgentPolicy = {
  type: string; version: string; autonomy: string; mayChange: boolean; versions: string[];
  model?: { primary: string; fallback?: string }; budget?: Budget; policyBudget?: Budget;
  limits: Record<string, unknown>; policyLimits: Record<string, unknown>;
  tools: { tool: string; declared: Rule; effective: Rule; readOnly?: boolean; switch?: string }[];
  skills: { id: string; version: string; settings?: Record<string, unknown> }[];
  settings: { skills?: Record<string, Record<string, unknown>> };
};
type Budget = { maxTokensPerCall: number; maxSpendPerCall: number | null; maxTokensPerSession: number; maxSpendPerSession: number | null;
  maxTokensPerDay: number; maxSpendPerDay: number | null };
type PolicyData = { version: number; mayChange: boolean; secondReview: boolean; levels: string[]; agents: AgentPolicy[];
  policy: { blockedModels: string[]; skillSettings: Record<string, Record<string, Record<string, unknown>>> }; nodes: { node: string; version?: number; current: boolean }[] };
type AgentPreview = { agentType: string; calls: number; askedNow: number; askedAfter: number; offAfter: number; askedActually: number;
  byAutonomy: Record<string, number>; examples: { sessionId: string; tool: string; args: unknown; at: string; before: string; after: string }[] };
type Preview = { days: number; version: number; loosens: boolean; diff: string[]; sessionsRead: number; complete: boolean; agents: AgentPreview[] };
type Change = Record<string, unknown> & { change: string };
type Draft = { base: number; changes: Record<string, Change> };

const LEVEL_WORDS: Record<string, [string, string]> = {
  SUGGEST: ['Suggest', 'Only proposes; a person carries out every change.'],
  APPROVE: ['Approve', 'Every call that changes something waits for a person.'],
  LIMITED: ['Limited', 'Asks only where its rules say, such as above a limit.'],
  FULL: ['Full', 'Never asks, except for tools switched to ask.'],
};
export const autonomyWord = (l: string) => LEVEL_WORDS[l]?.[0] || l;

export function Policies(props: PageProps) {
  const part = props.route.parts[0];
  return part === 'history' ? <History {...props} /> : part === 'reviews' ? <Reviews {...props} /> : <Editor {...props} />;
}

function draftKey(me: Me) { return `da-console-draft:${me.id}`; }
function loadDraft(me: Me): Draft | null {
  try { const d = JSON.parse(localStorage.getItem(draftKey(me)) || 'null'); return d && d.changes ? d : null; } catch { return null; }
}

function Editor({ me, route }: PageProps) {
  const { data, error } = useData<PolicyData>('policy', ['policy', 'agents']);
  const [draft, setDraft] = useState<Draft | null>(() => loadDraft(me));
  const [preview, setPreview] = useState<Preview | null>(null);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const [when, setWhen] = useState<'now' | 'later'>('now');
  const [at, setAt] = useState('');
  const focus = route.query.get('agent');
  const changes = useMemo(() => Object.values(draft?.changes || {}), [draft]);
  useEffect(() => {
    if (draft && Object.keys(draft.changes).length) localStorage.setItem(draftKey(me), JSON.stringify(draft));
    else localStorage.removeItem(draftKey(me));
  }, [draft]);
  // The preview follows the draft, and the policy in force.
  useEffect(() => {
    if (!data) return;
    let stale = false;
    const t = setTimeout(() => {
      api<Preview>('policy/preview', { changes, days: 7 }).then((p) => { if (!stale) { setPreview(p); setPreviewError(null); } })
        .catch((e) => { if (!stale) setPreviewError(e.message); });
    }, changes.length ? 350 : 0);
    return () => { stale = true; clearTimeout(t); };
  }, [JSON.stringify(changes), data?.version]);
  useEffect(() => {
    if (focus && data) document.getElementById(`agent-${focus}`)?.scrollIntoView({ block: 'start' });
  }, [focus, !!data]);

  if (error) return <section class="page"><PageHead title="Policies" /><Problem error={error} /></section>;
  if (!data) return <section class="page"><PageHead title="Policies" /><p class="loading">Reading the policy</p></section>;

  const set = (key: string, change: Change | null) => setDraft((d) => {
    const next: Draft = { base: d?.base ?? data.version, changes: { ...(d?.changes || {}) } };
    if (change) next.changes[key] = change; else delete next.changes[key];
    return Object.keys(next.changes).length ? next : null;
  });
  const drafted = (key: string) => draft?.changes[key];
  const stale = draft && draft.base !== data.version;
  const needsReview = !!(data.secondReview && preview?.loosens);
  const later = when === 'later';
  const atInstant = later && at ? new Date(at) : null;
  const atBad = later && (!atInstant || isNaN(atInstant.getTime()) || atInstant.getTime() < Date.now());
  const action = needsReview ? 'Send for review' : later ? 'Schedule' : 'Apply';
  const apply = async () => {
    if (!draft) return;
    setBusy(true);
    try {
      if (!needsReview && !later) {
        const o = await api<Outcome & { needsReview?: boolean }>('policy/change', { changes, expectedVersion: draft.base, reason });
        if (o.done) { notify(`Applied. ${o.message.split('; ').map(diffWords).join('; ')}`); setDraft(null); setReason(''); }
        else notify(o.message, 'bad');
      } else {
        const o = await api<Outcome>('policy/propose', { changes, expectedVersion: draft.base, reason,
          applyAt: atInstant ? atInstant.toISOString() : undefined });
        if (!o.done) notify(o.message, 'bad');
        else {
          const p = o.after as Proposal;
          notify(p.status === 'WAITING_REVIEW' ? 'Sent for review. It applies once another policy admin approves it.'
            : p.status === 'SCHEDULED' ? `Scheduled for ${clock(p.applyAt)}.` : 'Applied.');
          setDraft(null); setReason(''); setWhen('now'); setAt('');
          if (p.status !== 'APPLIED') location.hash = `#/policies/reviews/${p.id}`;
        }
      }
    } catch (e: any) { notify(e.message, 'bad'); }
    setBusy(false);
  };
  const lagging = data.nodes.filter((n) => !n.current);
  const models = Array.from(new Set(data.agents.flatMap((a) => [a.model?.primary, a.model?.fallback]).filter(Boolean) as string[])).sort();
  const blocked = (m: string) => {
    const d = drafted(`model|${m}`);
    return d ? !!d.blocked : data.policy.blockedModels.includes(m);
  };
  const byType = new Map((preview?.agents || []).map((p) => [p.agentType, p]));

  return <section class="page policies">
    <PageHead title="Policies"><a class="btn" href="#/policies/reviews">Reviews and schedule</a><a class="btn" href="#/policies/history">History</a></PageHead>
    <p class="hint nodes" role="status">
      Version {data.version} {lagging.length === 0
        ? `is in force on ${data.nodes.length === 1 ? 'the one node' : `all ${data.nodes.length} nodes`}.`
        : `is in force on ${data.nodes.length - lagging.length} of ${data.nodes.length} nodes; waiting for ${lagging.map((n) => n.node.replace(/^.*@/, '')).join(', ')}.`}
      {!data.mayChange && ' You can read the policy; changing it needs the policy admin role.'}
    </p>
    <div class="policy-layout">
      <div class="policy-agents">
        {data.agents.map((a) => {
          const pv = byType.get(a.type);
          const level = (drafted(`autonomy|${a.type}`)?.level as string) || a.autonomy;
          const can = data.mayChange && a.mayChange;
          return <section key={a.type} id={`agent-${a.type}`} class={`block agent-policy${focus === a.type ? ' focus' : ''}`}>
            <div class="block-head"><h2><a href={link('agents', a.type)}>{a.type}</a></h2>
              {pv && <span class="hint">{pv.calls ? `${pv.calls} calls that change something in the last ${preview!.days} days` : `No calls that change something in the last ${preview!.days} days`}</span>}</div>

            <fieldset class="levels" disabled={!can}>
              <legend>Autonomy</legend>
              {data.levels.map((l) => {
                const n = pv?.byAutonomy[l];
                return <label key={l} class={`level${l === level ? ' on' : ''}${l === a.autonomy ? ' current' : ''}`}>
                  <input type="radio" name={`aut-${a.type}`} checked={l === level}
                    onChange={() => set(`autonomy|${a.type}`, l === a.autonomy ? null : { change: 'autonomy', agentType: a.type, level: l })} />
                  <span class="level-name">{LEVEL_WORDS[l][0]}{l === a.autonomy && <span class="in-force">in force</span>}</span>
                  <span class="level-what">{LEVEL_WORDS[l][1]}</span>
                  <span class="level-preview">{pv && pv.calls ? `would have asked ${n} of ${pv.calls}` : pv ? 'no calls to count' : '…'}</span>
                </label>;
              })}
            </fieldset>

            <div class="policy-cols">
              <Limits a={a} can={can} draft={drafted(`limits|${a.type}`)} onChange={(c) => set(`limits|${a.type}`, c)} />
              <DailyBudget a={a} can={can} draft={drafted(`budget|${a.type}`)} onChange={(c) => set(`budget|${a.type}`, c)} />
            </div>
            {a.skills.filter((sk) => scalars(a.settings.skills?.[sk.id]).length).map((sk) =>
              <SkillSettings key={sk.id} a={a} skill={sk.id} can={can} fromPolicy={data.policy.skillSettings?.[a.type]?.[sk.id] || {}}
                draft={drafted(`skill|${a.type}|${sk.id}`)} onChange={(c) => set(`skill|${a.type}|${sk.id}`, c)} />)}

            <h3 class="sec">Tools</h3>
            <table class="grid compact tools">
              <thead><tr><th scope="col">Tool</th><th scope="col">Rule in force</th><th scope="col">Switch</th></tr></thead>
              <tbody>{a.tools.map((t) => {
                const key = `tool|${a.type}|${t.tool}`;
                const now = t.switch || 'ON';
                const value = (drafted(key)?.setting as string) || now;
                return <tr key={t.tool} class={drafted(key) ? 'drafted' : ''}>
                  <th scope="row">{t.tool}{t.readOnly && <span class="sub-line">reads only</span>}</th>
                  <td>{ruleWords(t.effective)}</td>
                  <td><div class="seg" role="radiogroup" aria-label={`${t.tool} switch`}>
                    {['ON', 'ASK', 'OFF'].map((s) => <button key={s} type="button" class="seg-btn" role="radio" aria-checked={value === s}
                      aria-pressed={value === s} disabled={!can}
                      onClick={() => set(key, s === now ? null : { change: 'tool', agentType: a.type, tool: t.tool, setting: s })}>
                      {s === 'ON' ? 'On' : s === 'ASK' ? 'Ask' : 'Off'}</button>)}
                  </div></td>
                </tr>;
              })}</tbody>
            </table>
          </section>;
        })}

        {models.length > 0 && <section class="block">
          <div class="block-head"><h2>Models</h2></div>
          <p class="hint">A blocked model is not called; agents that use it as their first choice go to their fallback.</p>
          <ul class="rows">{models.map((m) => <li key={m}>
            <label class="check"><input type="checkbox" checked={blocked(m)} disabled={!data.mayChange}
              onChange={(e) => {
                const on = (e.target as HTMLInputElement).checked;
                set(`model|${m}`, on === data.policy.blockedModels.includes(m) ? null : { change: 'model', model: m, blocked: on });
              }} /> Block {m}</label>
            <span class="meta">used by {data.agents.filter((a) => a.model?.primary === m || a.model?.fallback === m).map((a) => a.type).join(', ')}</span>
          </li>)}</ul>
        </section>}
      </div>

      <aside class="draft" aria-label="Draft">
        <h2>Draft</h2>
        {!changes.length && <p class="hint">No changes yet. What you change on the left collects here, with what it would have done, until you apply it.</p>}
        {changes.length > 0 && <>
          {stale && <p class="banner warn">The policy changed to version {data.version} since you started this draft. Applying it is refused; discard it and start again.</p>}
          <Problem error={previewError} />
          {preview && <>
            <ul class="diff-lines">{preview.diff.length ? preview.diff.map((d) => <li key={d}>{diffWords(d)}</li>) : <li>Nothing would change.</li>}</ul>
            <h3 class="sec">In the last {preview.days} days</h3>
            <ul class="rows">{preview.agents.filter((p) => p.calls && (p.askedNow !== p.askedAfter || p.offAfter)).map((p) =>
              <li key={p.agentType}><b>{p.agentType}</b><span class="meta">asked about {p.askedNow} of {p.calls} calls; with this draft {p.askedAfter}{p.offAfter ? `, and ${p.offAfter} refused` : ''}</span></li>)}
              {preview.agents.every((p) => !p.calls || (p.askedNow === p.askedAfter && !p.offAfter)) && <li><span class="meta">No recent call would have been asked about differently.</span></li>}
            </ul>
            {preview.agents.some((p) => p.examples.length) && <details class="used"><summary>Calls that change</summary>
              <ul class="rows">{preview.agents.flatMap((p) => p.examples.map((x, i) => <li key={p.agentType + i}>
                <b>{x.tool}</b><span class="meta">{summary(x.args)}</span><span class="meta">{x.before} then {x.after}</span><span class="meta">{ago(x.at)}</span></li>))}</ul>
            </details>}
            {!preview.complete && <p class="hint">Counted from the {preview.sessionsRead} most recent sessions only.</p>}
            {preview.loosens && <p class="banner warn">This gives agents more room than they have now.
              {data.secondReview && ' Another policy admin must approve it before it applies.'}</p>}
          </>}
          <label class="fld">Reason (goes in the audit log)
            <textarea rows={2} value={reason} onInput={(e) => setReason((e.target as HTMLTextAreaElement).value)} /></label>
          <fieldset class="when">
            <legend>When it applies</legend>
            <label><input type="radio" name="when" checked={!later} onChange={() => setWhen('now')} />
              {needsReview ? 'As soon as it is approved' : 'Now'}</label>
            <label><input type="radio" name="when" checked={later} onChange={() => setWhen('later')} />
              {needsReview ? 'At a set time, once approved' : 'At a set time'}</label>
            {later && <label class="fld">Time (your clock)
              <input type="datetime-local" value={at} onInput={(e) => setAt((e.target as HTMLInputElement).value)} /></label>}
            {later && at && atBad && <p class="hint bad-text">Pick a time in the future.</p>}
          </fieldset>
          <div class="dlg-actions">
            <button class="btn" onClick={() => setDraft(null)}>Discard</button>
            <button class="btn primary" disabled={!reason.trim() || busy || !!stale || atBad} onClick={apply}>{action}</button>
          </div>
        </>}
      </aside>
    </div>
  </section>;
}

/** A diff line from the server in words: "autonomy.refunder: (none) → APPROVE" reads "refunder autonomy: Limited becomes Approve". */
export function diffWords(line: string): string {
  const m = line.match(/^([^:]+): (.*) → (.*)$/);
  if (!m) return line;
  const [, path, was, now] = m;
  const parts = path.split('.');
  const what = parts[0] === 'autonomy' ? `${parts.slice(1).join('.')} autonomy`
    : parts[0] === 'tools' ? `${parts[1]} tool ${parts.slice(2).join('.')}`
    : parts[0] === 'limits' ? `${parts[1]} limit ${parts.slice(2).join('.')}`
    : parts[0] === 'budgets' ? `${parts[1]} budget ${parts.slice(2).join('.').replace(/^max/, '')}`
    : parts[0] === 'skillSettings' ? (parts.length > 2 ? `${parts[1]} setting ${parts.slice(2).join('.')}` : `${parts[1]} skill settings`)
    : parts[0] === 'blockedModels' ? 'blocked models' : path;
  const word = (v: string) => parts[0] === 'autonomy' ? (v === '(none)' ? 'Limited' : autonomyWord(v))
    : parts[0] === 'tools' ? (v === '(none)' ? 'on' : v.toLowerCase()) : v === '(none)' ? 'not set' : v;
  return `${what}: ${word(was)} becomes ${word(now)}`;
}

function summary(args: unknown): string {
  if (!args || typeof args !== 'object') return args == null ? 'arguments erased' : String(args);
  return Object.entries(args as Record<string, unknown>).map(([k, v]) => `${k} ${typeof v === 'number' ? Number(v.toFixed(6)) : typeof v === 'object' ? JSON.stringify(v) : v}`).join(', ');
}

function Limits({ a, can, draft, onChange }: { a: AgentPolicy; can: boolean; draft?: Change; onChange: (c: Change | null) => void }) {
  const keys = Object.keys(a.limits);
  const values = (draft?.limits as Record<string, unknown>) || a.policyLimits;
  const [text, setText] = useState<Record<string, string>>({});
  useEffect(() => { setText({}); }, [draft == null]);
  if (!keys.length) return <div><h3 class="sec">Limits</h3><p class="hint">This agent's rules read no limits.</p></div>;
  const edit = (k: string, raw: string) => {
    setText((t) => ({ ...t, [k]: raw }));
    const n = Number(raw);
    if (raw.trim() === '' || !Number.isFinite(n) || n < 0) return;
    const next = { ...a.policyLimits, ...(draft?.limits as object || {}), [k]: n };
    const same = Object.keys(next).every((x) => String(next[x as keyof typeof next]) === String(a.policyLimits[x] ?? a.limits[x]));
    onChange(same ? null : { change: 'limits', agentType: a.type, limits: next });
  };
  return <div>
    <h3 class="sec">Limits</h3>
    {keys.map((k) => {
      const shown = text[k] ?? String(values[k] ?? a.limits[k]);
      const n = Number(shown);
      const bad = shown.trim() === '' || !Number.isFinite(n) || n < 0;
      const changed = !bad && String(n) !== String(a.limits[k]);
      return <label key={k} class={`fld inline${changed ? ' changed' : ''}${bad ? ' invalid' : ''}`}>{k}
        <input inputMode="decimal" value={shown} disabled={!can} aria-invalid={bad} onInput={(e) => edit(k, (e.target as HTMLInputElement).value)} />
        {bad ? <span class="sf-err">A number of 0 or more</span> : changed ? <span class="sf-was">was {String(a.limits[k])}</span> : null}
      </label>;
    })}
  </div>;
}

function DailyBudget({ a, can, draft, onChange }: { a: AgentPolicy; can: boolean; draft?: Change; onChange: (c: Change | null) => void }) {
  const base: Budget = a.policyBudget || a.budget || { maxTokensPerCall: 0, maxSpendPerCall: null, maxTokensPerSession: 0, maxSpendPerSession: null, maxTokensPerDay: 0, maxSpendPerDay: null };
  const cur = (draft?.budget as Budget) || base;
  const [text, setText] = useState<{ spend?: string; tokens?: string }>({});
  useEffect(() => { setText({}); }, [draft == null]);
  const spend = text.spend ?? (cur.maxSpendPerDay == null ? '' : String(cur.maxSpendPerDay));
  const tokens = text.tokens ?? (cur.maxTokensPerDay ? String(cur.maxTokensPerDay) : '');
  const badS = spend.trim() !== '' && (!Number.isFinite(Number(spend)) || Number(spend) < 0);
  const badT = tokens.trim() !== '' && (!Number.isInteger(Number(tokens)) || Number(tokens) < 0);
  const update = (s: string, t: string) => {
    if ((s.trim() !== '' && (!Number.isFinite(Number(s)) || Number(s) < 0)) || (t.trim() !== '' && (!Number.isInteger(Number(t)) || Number(t) < 0))) return;
    const next: Budget = { ...base, maxSpendPerDay: s.trim() === '' ? null : Number(s), maxTokensPerDay: t.trim() === '' ? 0 : Number(t) };
    const same = next.maxSpendPerDay === base.maxSpendPerDay && next.maxTokensPerDay === base.maxTokensPerDay;
    onChange(same ? null : { change: 'budget', agentType: a.type, budget: next });
  };
  return <div>
    <h3 class="sec">Daily budget</h3>
    <label class={`fld inline${draft ? ' changed' : ''}${badS ? ' invalid' : ''}`}>Spend per day
      <input inputMode="decimal" value={spend} placeholder="no limit" disabled={!can} aria-invalid={badS}
        onInput={(e) => { const v = (e.target as HTMLInputElement).value; setText((x) => ({ ...x, spend: v })); update(v, tokens); }} />
      {badS && <span class="sf-err">A number of 0 or more, or empty for no limit</span>}</label>
    <label class={`fld inline${draft ? ' changed' : ''}${badT ? ' invalid' : ''}`}>Tokens per day
      <input inputMode="numeric" value={tokens} placeholder="no limit" disabled={!can} aria-invalid={badT}
        onInput={(e) => { const v = (e.target as HTMLInputElement).value; setText((x) => ({ ...x, tokens: v })); update(spend, v); }} />
      {badT && <span class="sf-err">A whole number, or empty for no limit</span>}</label>
    <p class="hint">{a.policyBudget ? 'Set by the policy.' : 'As the agent declares it.'}</p>
  </div>;
}

const scalars = (o?: Record<string, unknown>) => Object.entries(o || {}).filter(([, v]) => typeof v === 'number' || typeof v === 'string' || typeof v === 'boolean');

/** A skill's settings that rules and prompts read, such as a refund limit. Numbers are checked as you type. */
function SkillSettings({ a, skill, can, fromPolicy, draft, onChange }: { a: AgentPolicy; skill: string; can: boolean;
  fromPolicy: Record<string, unknown>; draft?: Change; onChange: (c: Change | null) => void }) {
  const effective = a.settings.skills?.[skill] || {};
  const values = { ...effective, ...((draft?.settings as Record<string, unknown>) || {}) };
  const [text, setText] = useState<Record<string, string>>({});
  useEffect(() => { setText({}); }, [draft == null]);
  const edit = (k: string, raw: string, kind: string) => {
    setText((t) => ({ ...t, [k]: raw }));
    let v: unknown = raw;
    if (kind === 'number') { const n = Number(raw); if (raw.trim() === '' || !Number.isFinite(n)) return; v = n; }
    if (kind === 'boolean') v = raw === 'true';
    const next = { ...fromPolicy, ...((draft?.settings as object) || {}), [k]: v } as Record<string, unknown>;
    const same = Object.keys(next).every((x) => String(next[x]) === String(fromPolicy[x] ?? effective[x]));
    onChange(same ? null : { change: 'skillSettings', agentType: a.type, skillId: skill, settings: next });
  };
  return <div>
    <h3 class="sec">Settings of the {skill} skill</h3>
    <div class="policy-cols">{scalars(effective).map(([k, orig]) => {
      const kind = typeof orig;
      const shown = text[k] ?? String(values[k]);
      const bad = kind === 'number' && (shown.trim() === '' || !Number.isFinite(Number(shown)));
      const changed = !bad && shown !== String(orig);
      return <label key={k} class={`fld inline${changed ? ' changed' : ''}${bad ? ' invalid' : ''}`}>{k}
        {kind === 'boolean'
          ? <select value={shown} disabled={!can} onChange={(e) => edit(k, (e.target as HTMLSelectElement).value, kind)}><option>true</option><option>false</option></select>
          : <input inputMode={kind === 'number' ? 'decimal' : undefined} value={shown} disabled={!can} aria-invalid={bad}
              onInput={(e) => edit(k, (e.target as HTMLInputElement).value, kind)} />}
        {bad ? <span class="sf-err">A number</span> : changed ? <span class="sf-was">was {String(orig)}</span> : null}
      </label>;
    })}</div>
    {Object.keys(fromPolicy).length > 0 && <p class="hint">Some of these are set by the policy.</p>}
  </div>;
}

type VersionRow = { version: number; by: string; reason?: string; at?: string; revertedTo?: number; diff: string[] };

function History(_: PageProps) {
  const { data, error } = useData<{ versions: VersionRow[] }>('policy/history?limit=100', ['policy']);
  const pol = useData<PolicyData>('policy', ['policy']);
  const current = pol.data?.version ?? data?.versions[0]?.version ?? 0;
  const revert = async (v: number) => {
    const r = await ask({ title: v === 0 ? 'Go back to the empty policy' : `Make version ${v} current again`, confirm: 'Revert', reason: 'required',
      body: <p>This makes a new version, {current + 1}, with the settings of version {v}. Nothing is lost: you can revert this too.</p> });
    if (!r) return;
    try {
      const o = await api<Outcome>('policy/revert', { toVersion: v, expectedVersion: current, reason: r.reason });
      notify(o.message, o.done ? 'ok' : 'bad');
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  return <section class="page">
    <PageHead title="Policy history"><a class="btn" href="#/policies">Policies</a></PageHead>
    <Problem error={error} />
    {data && !data.versions.length && <Empty>No one has changed the policy yet. Agents run as their definitions say.</Empty>}
    {data && data.versions.length > 0 && <ol class="history">
      {data.versions.map((v) => <li key={v.version} class="block">
        <div class="block-head"><h2>Version {v.version}{v.version === current && <span class="in-force">in force</span>}</h2>
          <span class="hint" title={clock(v.at)}>{v.by}, {ago(v.at)}</span></div>
        {v.revertedTo != null && <p class="hint">Restored version {v.revertedTo}.</p>}
        {v.reason && <blockquote>{v.reason}</blockquote>}
        <ul class="diff-lines">{v.diff.length ? v.diff.map((d) => <li key={d}>{diffWords(d)}</li>) : <li>No values changed.</li>}</ul>
        {pol.data?.mayChange && v.version !== current && <button class="btn" onClick={() => revert(v.version)}>Revert to this version</button>}
      </li>)}
      {pol.data?.mayChange && current > 0 && <li class="block"><div class="block-head"><h2>Version 0</h2><span class="hint">the empty policy</span></div>
        <button class="btn" onClick={() => revert(0)}>Revert to the empty policy</button></li>}
    </ol>}
  </section>;
}

export type Proposal = { id: string; by: string; reason?: string; proposedAt: string; applyAt?: string; needsReview: boolean;
  status: 'WAITING_REVIEW' | 'SCHEDULED' | 'APPLIED' | 'REJECTED' | 'WITHDRAWN' | 'FAILED'; reviewedBy?: string; reviewNote?: string;
  reviewedAt?: string; appliedVersion?: number; message?: string; diff: string[]; baseVersion: number;
  mayReview?: boolean; mayWithdraw?: boolean; own?: boolean };

const STATUS: Record<Proposal['status'], [string, string]> = {
  WAITING_REVIEW: ['\u25cb', 'Waiting for review'],
  SCHEDULED: ['\u25f7', 'Scheduled'],
  APPLIED: ['\u25cf', 'Applied'],
  REJECTED: ['\u2715', 'Rejected'],
  WITHDRAWN: ['\u2013', 'Withdrawn'],
  FAILED: ['!', 'Could not apply'],
};

/** Proposed and scheduled policy changes: approve or reject someone else's, withdraw one that has not applied. */
function Reviews({ route }: PageProps) {
  const { data, error } = useData<{ secondReview: boolean; proposals: Proposal[] }>('policy/proposals', ['policy']);
  const focus = route.parts[1];
  useEffect(() => {
    if (focus && data) document.getElementById(`proposal-${focus}`)?.scrollIntoView({ block: 'start' });
  }, [focus, !!data]);
  const review = async (p: Proposal, approve: boolean) => {
    const r = await ask({ title: approve ? 'Approve this change' : 'Reject this change', confirm: approve ? 'Approve' : 'Reject',
      reason: approve ? 'optional' : 'required',
      body: <><ul class="diff-lines">{p.diff.map((d) => <li key={d}>{diffWords(d)}</li>)}</ul>
        <p>{approve ? (p.applyAt && new Date(p.applyAt).getTime() > Date.now() ? `It applies at ${clock(p.applyAt)}.` : 'It applies at once.')
          : `${p.by} sees your reason.`}</p></> });
    if (!r) return;
    try {
      const o = await api<Outcome>(`policy/proposals/${encodeURIComponent(p.id)}/review`, { approve, note: r.reason });
      notify(o.done ? (approve ? 'Approved.' : 'Rejected.') : o.message, o.done ? 'ok' : 'bad');
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  const withdraw = async (p: Proposal) => {
    const r = await ask({ title: 'Withdraw this change', confirm: 'Withdraw', reason: p.own ? 'optional' : 'required',
      body: <p>It will not apply. The draft is not kept; start again on the policies page if you need it.</p> });
    if (!r) return;
    try {
      const o = await api<Outcome>(`policy/proposals/${encodeURIComponent(p.id)}/withdraw`, { reason: r.reason });
      notify(o.done ? 'Withdrawn.' : o.message, o.done ? 'ok' : 'bad');
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  const open = (data?.proposals || []).filter((p) => p.status === 'WAITING_REVIEW' || p.status === 'SCHEDULED');
  const closed = (data?.proposals || []).filter((p) => !open.includes(p));
  const card = (p: Proposal) => <li key={p.id} id={`proposal-${p.id}`} class={`block proposal${p.id === focus ? ' focused' : ''}`}>
    <div class="block-head"><h2><span class={`mark st-${p.status.toLowerCase()}`} aria-hidden="true">{STATUS[p.status][0]}</span> {STATUS[p.status][1]}</h2>
      <span class="hint" title={clock(p.proposedAt)}>{p.by}{p.own ? ' (you)' : ''}, {ago(p.proposedAt)}</span></div>
    {p.reason && <blockquote>{p.reason}</blockquote>}
    <ul class="diff-lines">{p.diff.length ? p.diff.map((d) => <li key={d}>{diffWords(d)}</li>) : <li>No values would change.</li>}</ul>
    <p class="hint">
      {p.status === 'WAITING_REVIEW' && (p.own ? 'Another policy admin must approve it. ' : '')}
      {p.applyAt && (p.status === 'APPLIED' ? '' : `Set for ${clock(p.applyAt)}. `)}
      {p.reviewedBy && `${p.status === 'REJECTED' ? 'Rejected' : p.status === 'WITHDRAWN' ? 'Withdrawn' : 'Approved'} by ${p.reviewedBy}${p.reviewedAt ? `, ${ago(p.reviewedAt)}` : ''}. `}
      {p.appliedVersion != null && `Became version ${p.appliedVersion}. `}
      {p.status === 'FAILED' && p.message}
    </p>
    {p.reviewNote && <blockquote>{p.reviewNote}</blockquote>}
    {(p.mayReview || p.mayWithdraw) && <div class="dlg-actions start">
      {p.mayReview && <button class="btn primary" onClick={() => review(p, true)}>Approve</button>}
      {p.mayReview && <button class="btn" onClick={() => review(p, false)}>Reject</button>}
      {p.mayWithdraw && <button class="btn" onClick={() => withdraw(p)}>Withdraw</button>}
    </div>}
  </li>;
  return <section class="page">
    <PageHead title="Reviews and schedule"><a class="btn" href="#/policies">Policies</a><a class="btn" href="#/policies/history">History</a></PageHead>
    <Problem error={error} />
    {data && <p class="hint">{data.secondReview
      ? 'A change that gives agents more room applies only after a second policy admin approves it. Changes can also be set for a later time.'
      : 'Changes apply when made, or at the time set for them. Second review is off for this console.'}</p>}
    {data && !open.length && <Empty>Nothing is waiting. Changes sent for review or scheduled on the policies page show here.</Empty>}
    {open.length > 0 && <ol class="history">{open.map(card)}</ol>}
    {closed.length > 0 && <><h3 class="sec">Earlier</h3><ol class="history">{closed.map(card)}</ol></>}
  </section>;
}
