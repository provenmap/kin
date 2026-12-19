// Agents: every agent type with today's numbers, and one agent's versions, rollout, controls, recent turns and
// effective configuration.
import { useEffect, useState } from 'preact/hooks';
import { api, Outcome } from '../api';
import { link } from '../router';
import { PageHead, PageProps } from '../Shell';
import { ago, ask, clock, Empty, notify, Problem, State, useData, useTick } from '../ui';
import { Meter } from './Home';
import { autonomyWord } from './Policies';

type Row = {
  type: string; purpose?: string; state: string; version: string; latest: string;
  rollout?: { version: string; percent: number }; autonomy: string; pausedBy?: string; pausedReason?: string;
  turns: number; failed: number; p95Millis?: number; tokens?: number; spend?: string; spendLimit?: string; tokenLimit?: number;
  openApprovals: number;
};
type Rule = { mode: string; condition?: string; role?: string; timeoutSeconds?: number; escalateTo?: string };
type Version = {
  version: string; prompt?: { id: string; version: string; text: string }; model?: { primary: string; fallback?: string };
  budget?: Record<string, unknown>;
  tools: { tool: string; declared: Rule; effective: Rule; readOnly?: boolean; description?: string; switch?: string }[];
  skills: { id: string; version: string; required: boolean; description?: string; settings?: unknown }[];
  settings: Record<string, unknown>; agentCalls: { tool: string; agentType?: string; capability?: string }[];
  guardrails: number; hooks: number; origins: Record<string, string>;
};
type Turn = { sessionId: string; turnId: string; status: string; startedAt?: string; finishedAt?: string; millis?: number;
  tokens: number; cost?: string; failureKind?: string; viewer?: string };
type AgentPage = Row & { versions: Version[]; recentTurns: Turn[]; mayOperate: boolean; mayChangePolicy: boolean; policyVersion: number;
  policy: { autonomy: string; limits: Record<string, unknown>; budget?: Record<string, unknown>; tools: Record<string, string>; rules: Record<string, Rule> } };

export function Agents(props: PageProps) {
  return props.route.parts[0] ? <Agent type={props.route.parts[0]} {...props} /> : <AgentList {...props} />;
}

export function spendPercent(r: { spend?: string; spendLimit?: string; tokens?: number; tokenLimit?: number }): number | null {
  const s = r.spendLimit && Number(r.spendLimit) > 0 ? (100 * Number(r.spend || 0)) / Number(r.spendLimit) : null;
  const t = r.tokenLimit && r.tokenLimit > 0 ? (100 * (r.tokens || 0)) / r.tokenLimit : null;
  if (s == null && t == null) return null;
  return Math.round(Math.max(s || 0, t || 0));
}

const share = (part: number, all: number) => all ? `${Math.round((100 * part) / all)}%` : '–';
const secs = (ms?: number) => ms == null ? '–' : ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(ms < 10000 ? 1 : 0)} s`;

function AgentList(_: PageProps) {
  const { data, error } = useData<{ agents: Row[] }>('agents', ['agents', 'policy', 'approvals']);
  return <section class="page">
    <PageHead title="Agents" />
    <Problem error={error} />
    {!data && !error && <p class="loading">Reading agents</p>}
    {data && !data.agents.length && <Empty>No agent types you may see are registered.</Empty>}
    {data && data.agents.length > 0 && <div class="table-wrap"><table class="grid">
      <caption class="hint">Numbers are for today (UTC) on this console's node, from turns it saw finish.</caption>
      <thead><tr><th scope="col">Agent</th><th scope="col">State</th><th scope="col">Version</th><th scope="col">Autonomy</th>
        <th scope="col">Spend today</th><th scope="col" class="num">Turns</th><th scope="col" class="num">Failed</th>
        <th scope="col" class="num">Slowest 5%</th><th scope="col" class="num">Open approvals</th></tr></thead>
      <tbody>{data.agents.map((r) => {
        const pct = spendPercent(r);
        return <tr key={r.type}>
          <th scope="row"><a href={link('agents', r.type)}>{r.type}</a>{r.purpose && <div class="sub-line">{r.purpose}</div>}</th>
          <td><State value={r.state} />{r.pausedBy && <div class="sub-line">by {r.pausedBy}</div>}</td>
          <td>{r.version}{r.rollout && <div class="sub-line">{r.rollout.version} on {r.rollout.percent}% of sessions</div>}</td>
          <td>{autonomyWord(r.autonomy)}</td>
          <td>{pct != null ? <><Meter percent={pct} /><div class="sub-line">{r.spendLimit ? `${r.spend || 0} of ${r.spendLimit}` : `${r.tokens} of ${r.tokenLimit} tokens`}</div></>
            : <span class="sub-line">{r.spend || 0} spent, no daily limit</span>}</td>
          <td class="num">{r.turns}</td>
          <td class="num">{share(r.failed, r.turns)}</td>
          <td class="num">{secs(r.p95Millis)}</td>
          <td class="num">{r.openApprovals ? <a href={`#/approvals?view=all&agent=${encodeURIComponent(r.type)}`}>{r.openApprovals}</a> : 0}</td>
        </tr>;
      })}</tbody>
    </table></div>}
  </section>;
}

function Agent({ type }: { type: string } & PageProps) {
  useTick();
  const { data, error, reload } = useData<AgentPage>(`agents/${encodeURIComponent(type)}`, ['agents', 'policy', 'approvals'], [type]);
  const [left, setLeft] = useState<string>('');
  const [right, setRight] = useState<string>('');
  useEffect(() => {
    if (!data) return;
    const vs = data.versions.map((v) => v.version);
    if (!right || !vs.includes(right)) setRight(data.version || vs[vs.length - 1]);
    if (!left || !vs.includes(left)) setLeft(vs[Math.max(0, vs.indexOf(data.version) - 1)] || vs[0]);
  }, [data?.versions.length, data?.version]);
  if (error) return <section class="page"><PageHead title={type} /><Problem error={error} /><a href="#/agents">All agents</a></section>;
  if (!data) return <section class="page"><PageHead title={type} /><p class="loading">Reading {type}</p></section>;
  const run = async (path: string, body: unknown, done: string) => {
    try {
      const o = await api<Outcome>(`agents/${encodeURIComponent(type)}/${path}`, body);
      notify(o.done ? done : o.message, o.done ? 'ok' : 'bad');
      reload();
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  const pause = async () => {
    const r = await ask({ title: `Pause ${type}`, confirm: 'Pause', reason: 'required',
      body: <p>New turns wait until someone resumes it. Turns already running finish.</p> });
    if (r) run('pause', { reason: r.reason }, `${type} is paused`);
  };
  const resume = () => run('resume', {}, `${type} is running again`);
  const rollback = async () => {
    const others = data.versions.map((v) => v.version).filter((v) => v !== data.version);
    if (!others.length) { notify('There is no other version to roll back to', 'bad'); return; }
    const r = await ask({ title: `Roll back ${type}`, confirm: 'Roll back', reason: 'required', tone: 'bad',
      field: { label: 'Version to run', options: others.reverse() },
      body: <p>Every new turn uses the version you choose. Turns already running finish on {data.version}.</p> });
    if (r) run('rollback', { version: r.field, reason: r.reason }, `${type} now runs version ${r.field}`);
  };
  const rollout = async () => {
    const others = data.versions.map((v) => v.version).filter((v) => v !== data.version);
    const r = await ask({ title: `Roll out a version of ${type}`, confirm: 'Start the rollout', reason: 'required',
      field: { label: 'Version and share of sessions, such as 2 at 20', placeholder: `${others[others.length - 1] || data.latest} at 10` },
      body: <p>The share of sessions picked by session id runs the new version; the rest keep {data.version}. Leave it blank and confirm to stop a rollout.</p> });
    if (!r) return;
    const m = r.field.match(/^\s*(\S+)\s+(?:at\s+)?(\d{1,3})\s*%?\s*$/);
    if (!m) { notify('Write the version and the share, such as “2 at 20”', 'bad'); return; }
    run('rollout', { version: m[1], percent: Number(m[2]), expectedVersion: data.policyVersion, reason: r.reason },
      `${m[1]} now runs on ${m[2]}% of ${type} sessions`);
  };
  const pct = spendPercent(data);
  const vl = data.versions.find((v) => v.version === left);
  const vr = data.versions.find((v) => v.version === right);
  const current = data.versions.find((v) => v.version === data.version) || data.versions[data.versions.length - 1];
  return <section class="page agent">
    <PageHead title={type}>
      <State value={data.state} />
      {data.mayOperate && (data.state === 'paused'
        ? <button class="btn primary" onClick={resume}>Resume</button>
        : <button class="btn" onClick={pause}>Pause</button>)}
      {data.mayOperate && data.versions.length > 1 && <button class="btn" onClick={rollback}>Roll back</button>}
      {data.mayChangePolicy && data.versions.length > 1 && <button class="btn" onClick={rollout}>Roll out a version</button>}
    </PageHead>
    {data.purpose && <p class="lede">{data.purpose}</p>}
    {data.state === 'paused' && <p class="banner warn">Paused{data.pausedBy ? ` by ${data.pausedBy}` : ''}{data.pausedReason ? `: “${data.pausedReason}”` : ''}. New turns wait.</p>}
    <dl class="facts">
      <div><dt>Version</dt><dd>{data.version}{data.rollout && <span class="sub-line">{data.rollout.version} on {data.rollout.percent}%</span>}</dd></div>
      <div><dt>Autonomy</dt><dd><a href={`#/policies?agent=${encodeURIComponent(type)}`}>{autonomyWord(data.autonomy)}</a></dd></div>
      <div><dt>Spend today</dt><dd>{pct != null ? <Meter percent={pct} /> : null}<span class="sub-line">{data.spend || 0}{data.spendLimit ? ` of ${data.spendLimit}` : ', no daily limit'}</span></dd></div>
      <div><dt>Turns today</dt><dd>{data.turns}<span class="sub-line">{share(data.failed, data.turns)} failed</span></dd></div>
      <div><dt>Slowest 5%</dt><dd>{secs(data.p95Millis)}</dd></div>
      <div><dt>Open approvals</dt><dd>{data.openApprovals ? <a href={`#/approvals?view=all&agent=${encodeURIComponent(type)}`}>{data.openApprovals}</a> : 0}</dd></div>
    </dl>

    <section class="block">
      <div class="block-head"><h2>Versions</h2>
        {data.versions.length > 1 && <div class="compare">
          <label>Compare <select value={left} onChange={(e) => setLeft((e.target as HTMLSelectElement).value)}>
            {data.versions.map((v) => <option key={v.version}>{v.version}</option>)}</select></label>
          <label>with <select value={right} onChange={(e) => setRight((e.target as HTMLSelectElement).value)}>
            {data.versions.map((v) => <option key={v.version}>{v.version}</option>)}</select></label>
        </div>}
      </div>
      <ul class="chips">{data.versions.map((v) => <li key={v.version} class={v.version === data.version ? 'on' : ''}>
        {v.version}{v.version === data.version ? ' (running)' : data.rollout?.version === v.version ? ` (on ${data.rollout.percent}%)` : ''}</li>)}</ul>
      {data.versions.length > 1 && vl && vr && <VersionDiff a={vl} b={vr} />}
    </section>

    <section class="block">
      <div class="block-head"><h2>Recent turns</h2></div>
      {!data.recentTurns.length ? <Empty>No turns have finished since this console started.</Empty>
        : <div class="table-wrap"><table class="grid compact">
          <thead><tr><th scope="col">Finished</th><th scope="col">Session</th><th scope="col">State</th>
            <th scope="col" class="num">Took</th><th scope="col" class="num">Tokens</th><th scope="col" class="num">Cost</th><th scope="col"><span class="sr">Transcript</span></th></tr></thead>
          <tbody>{data.recentTurns.map((t) => <tr key={t.sessionId + t.turnId}>
            <td title={clock(t.finishedAt || t.startedAt)}>{t.finishedAt ? ago(t.finishedAt) : `started ${ago(t.startedAt)}`}</td>
            <td class="mono">{t.sessionId}</td>
            <td><State value={t.status} />{t.failureKind && <span class="sub-line">{t.failureKind.toLowerCase().replace(/_/g, ' ')}</span>}</td>
            <td class="num">{secs(t.millis)}</td><td class="num">{t.tokens}</td><td class="num">{t.cost ?? '–'}</td>
            <td>{t.viewer ? <a href={t.viewer} target="_blank" rel="noopener">Transcript</a> : null}</td>
          </tr>)}</tbody>
        </table></div>}
    </section>

    {current && <section class="block">
      <div class="block-head"><h2>Effective configuration of {current.version}</h2></div>
      <p class="hint">What a turn runs with now: the definition, its profiles and skills, and the policy on top.</p>
      <h3 class="sec">Tools</h3>
      <div class="table-wrap"><table class="grid compact">
        <thead><tr><th scope="col">Tool</th><th scope="col">Declared</th><th scope="col">In force</th><th scope="col">Came from</th></tr></thead>
        <tbody>{current.tools.map((t) => <tr key={t.tool}>
          <th scope="row">{t.tool}{t.readOnly && <span class="sub-line">reads only, never asks</span>}</th>
          <td>{ruleWords(t.declared)}</td>
          <td>{t.switch === 'OFF' ? <State value="FAILED" label="switched off" /> : ruleWords(t.effective)}
            {sameRule(t.declared, t.effective) ? null : <span class="sub-line">set by the policy</span>}</td>
          <td class="sub-line">{current.origins['tool:' + t.tool] || 'the definition'}</td>
        </tr>)}</tbody>
      </table></div>
      <dl class="facts small">
        <div><dt>Model</dt><dd>{current.model?.primary}{current.model?.fallback && <span class="sub-line">falls back to {current.model.fallback}</span>}<span class="sub-line">{current.origins.model || 'the definition'}</span></dd></div>
        <div><dt>Prompt</dt><dd>{current.prompt ? `${current.prompt.id} ${current.prompt.version}` : '–'}<span class="sub-line">{current.origins.prompt || 'the definition'}</span></dd></div>
        <div><dt>Guardrails and hooks</dt><dd>{current.guardrails} and {current.hooks}</dd></div>
        <div><dt>Limits in force</dt><dd>{Object.keys(data.policy.limits).length ? Object.entries(data.policy.limits).map(([k, v]) => `${k} ${v}`).join(', ') : 'set by the application'}</dd></div>
      </dl>
      {current.skills.length > 0 && <>
        <h3 class="sec">Skills</h3>
        <ul class="rows">{current.skills.map((s) => <li key={s.id}><b>{s.id}</b><span class="meta">{s.version}</span>
          {s.required && <span class="meta">required</span>}{s.description && <span class="meta">{s.description}</span>}
          <span class="meta">{current.origins['skill:' + s.id] || ''}</span></li>)}</ul>
      </>}
      {current.agentCalls.length > 0 && <>
        <h3 class="sec">Agents it can call</h3>
        <ul class="rows">{current.agentCalls.map((c) => <li key={c.tool}><b>{c.tool}</b><span class="meta">{c.agentType ? <a href={link('agents', c.agentType)}>{c.agentType}</a> : `any agent able to ${c.capability}`}</span></li>)}</ul>
      </>}
    </section>}
  </section>;
}

export function ruleWords(r?: Rule): string {
  if (!r) return '–';
  const who = r.role ? ` (${r.role})` : '';
  switch (r.mode) {
    case 'NEVER_ASK': return 'runs without asking';
    case 'ALWAYS_ASK': return `always asks${who}`;
    case 'PROPOSE_ONLY': return `only proposes${who}`;
    case 'ASK_ABOVE_LIMIT': return `asks when ${r.condition || 'over a limit'}${who}`;
    default: return r.mode;
  }
}

const sameRule = (a: Rule, b: Rule) => a.mode === b.mode && (a.condition || '') === (b.condition || '') && (a.role || '') === (b.role || '');

/** What changed between two versions: prompt lines, model, budget, tools and skills. */
function VersionDiff({ a, b }: { a: Version; b: Version }) {
  if (a.version === b.version) return <p class="hint">Pick two different versions to compare them.</p>;
  const rows: [string, string, string][] = [];
  const m = (v?: Version['model']) => v ? v.primary + (v.fallback ? `, then ${v.fallback}` : '') : '–';
  if (m(a.model) !== m(b.model)) rows.push(['Model', m(a.model), m(b.model)]);
  const bud = (x?: Record<string, unknown>) => x ? Object.entries(x).filter(([, v]) => v != null && v !== 0 && v !== '0').map(([k, v]) => `${k.replace(/^max/, '')} ${v}`).join(', ') || 'none' : 'none';
  if (bud(a.budget) !== bud(b.budget)) rows.push(['Budget', bud(a.budget), bud(b.budget)]);
  const ta = new Map(a.tools.map((t) => [t.tool, t])); const tb = new Map(b.tools.map((t) => [t.tool, t]));
  for (const [name, t] of tb) {
    const o = ta.get(name);
    if (!o) rows.push([`Tool ${name}`, 'not granted', ruleWords(t.declared)]);
    else if (!sameRule(o.declared, t.declared)) rows.push([`Tool ${name}`, ruleWords(o.declared), ruleWords(t.declared)]);
  }
  for (const [name, o] of ta) if (!tb.has(name)) rows.push([`Tool ${name}`, ruleWords(o.declared), 'not granted']);
  const sa = new Map(a.skills.map((s) => [s.id, s.version])); const sb = new Map(b.skills.map((s) => [s.id, s.version]));
  for (const [id, v] of sb) if (sa.get(id) !== v) rows.push([`Skill ${id}`, sa.get(id) || 'not used', v]);
  for (const [id, v] of sa) if (!sb.has(id)) rows.push([`Skill ${id}`, v, 'not used']);
  const pa = a.prompt?.text || ''; const pb = b.prompt?.text || '';
  const lines = pa === pb ? null : lineDiff(pa.split('\n'), pb.split('\n'));
  return <div class="vdiff">
    {!rows.length && !lines && <p class="hint">{a.version} and {b.version} have the same prompt, model, budget, tools and skills.</p>}
    {rows.length > 0 && <table class="grid compact">
      <thead><tr><th scope="col">What</th><th scope="col">{a.version}</th><th scope="col">{b.version}</th></tr></thead>
      <tbody>{rows.map(([w, x, y]) => <tr key={w}><th scope="row">{w}</th><td class="was">{x}</td><td class="now">{y}</td></tr>)}</tbody>
    </table>}
    {lines && <>
      <h3 class="sec">Prompt {a.prompt?.version} and {b.prompt?.version}</h3>
      <pre class="diff" aria-label="Prompt differences: lines starting with minus were removed, with plus were added">{lines.map(([op, l], i) =>
        <span key={i} class={op === '+' ? 'add' : op === '-' ? 'del' : ''}>{op} {l}{'\n'}</span>)}</pre>
    </>}
  </div>;
}

/** A line diff by longest common subsequence; enough for prompts. */
export function lineDiff(a: string[], b: string[]): [string, string][] {
  const n = a.length, m = b.length;
  const t: number[][] = Array.from({ length: n + 1 }, () => new Array(m + 1).fill(0));
  for (let i = n - 1; i >= 0; i--) for (let j = m - 1; j >= 0; j--) t[i][j] = a[i] === b[j] ? t[i + 1][j + 1] + 1 : Math.max(t[i + 1][j], t[i][j + 1]);
  const out: [string, string][] = [];
  let i = 0, j = 0;
  while (i < n && j < m) {
    if (a[i] === b[j]) { out.push([' ', a[i]]); i++; j++; }
    else if (t[i + 1][j] >= t[i][j + 1]) out.push(['-', a[i++]]);
    else out.push(['+', b[j++]]);
  }
  while (i < n) out.push(['-', a[i++]]);
  while (j < m) out.push(['+', b[j++]]);
  return out;
}
