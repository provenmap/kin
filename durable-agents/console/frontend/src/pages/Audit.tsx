// Audit: every control and decision, searched by who, what, target and time, with the reason and the before and
// after. Exports to CSV with the same filters.
import { useState } from 'preact/hooks';
import { go } from '../router';
import { PageHead, PageProps } from '../Shell';
import { clock, Empty, Json, Problem, State, useData } from '../ui';

type Entry = { id: string; at: string; by: string; action: string; targetKind?: string; target?: string; reason?: string;
  before?: unknown; after?: unknown; outcome: string; detail?: string };

const KINDS = ['agent', 'session', 'turn', 'task', 'instance', 'step', 'workflow', 'trigger', 'robot', 'policy', 'subject'];
const words = (a: string) => a.toLowerCase().replace(/_/g, ' ');

export function Audit({ route }: PageProps) {
  const q = route.query;
  const [form, setForm] = useState({ by: q.get('by') || '', target: q.get('target') || '', q: q.get('q') || '' });
  const params = new URLSearchParams();
  for (const k of ['by', 'action', 'targetKind', 'target', 'q', 'from', 'to']) if (q.get(k)) params.set(k, q.get(k)!);
  params.set('limit', '500');
  const { data, error } = useData<{ entries: Entry[]; actions: string[] }>(`audit?${params}`, ['audit'], [params.toString()]);
  const [open, setOpen] = useState<string | null>(null);
  const set = (changes: Record<string, string>) => {
    const n = new URLSearchParams(q);
    for (const [k, v] of Object.entries(changes)) { if (v) n.set(k, v); else n.delete(k); }
    go(`audit${n.toString() ? '?' + n : ''}`);
  };
  const exportParams = new URLSearchParams(params); exportParams.set('limit', '5000');
  return <section class="page">
    <PageHead title="Audit log"><a class="btn" href={`api/v1/audit.csv?${exportParams}`} download="audit.csv">Export CSV</a></PageHead>
    <form class="filters" onSubmit={(e) => { e.preventDefault(); set(form); }}>
      <label>Who <input value={form.by} placeholder="Person id" onInput={(e) => setForm({ ...form, by: (e.target as HTMLInputElement).value })} /></label>
      <label>What <select value={q.get('action') || ''} onChange={(e) => set({ action: (e.target as HTMLSelectElement).value })}>
        <option value="">Every action</option>{(data?.actions || []).map((a) => <option key={a} value={a}>{words(a)}</option>)}</select></label>
      <label>Target <select value={q.get('targetKind') || ''} onChange={(e) => set({ targetKind: (e.target as HTMLSelectElement).value })}>
        <option value="">Any kind</option>{KINDS.map((k) => <option key={k}>{k}</option>)}</select></label>
      <label>Target id <input value={form.target} onInput={(e) => setForm({ ...form, target: (e.target as HTMLInputElement).value })} /></label>
      <label>Reason contains <input value={form.q} onInput={(e) => setForm({ ...form, q: (e.target as HTMLInputElement).value })} /></label>
      <label>From <input type="date" value={q.get('from') || ''} onChange={(e) => set({ from: (e.target as HTMLInputElement).value })} /></label>
      <label>To <input type="date" value={q.get('to') || ''} onChange={(e) => set({ to: (e.target as HTMLInputElement).value })} /></label>
      <button class="btn" type="submit">Search</button>
    </form>
    <p class="hint">Without dates, the last 7 days. Times are shown in your browser's time zone.</p>
    <Problem error={error} />
    {data && !data.entries.length && <Empty>Nothing in the log matches.</Empty>}
    {data && data.entries.length > 0 && <div class="table-wrap"><table class="grid compact audit">
      <thead><tr><th scope="col">When</th><th scope="col">Who</th><th scope="col">What</th><th scope="col">Target</th><th scope="col">Outcome</th><th scope="col">Reason</th></tr></thead>
      <tbody>{data.entries.map((e) => [
        <tr key={e.id} class={open === e.id ? 'open' : ''}>
          <td>{clock(e.at)}</td><td>{e.by}</td>
          <td><button class="linkish" aria-expanded={open === e.id} onClick={() => setOpen(open === e.id ? null : e.id)}>{words(e.action)}</button></td>
          <td>{e.targetKind && <span class="sub-line">{e.targetKind}</span>}<span class="mono">{e.target}</span></td>
          <td><State value={e.outcome === 'FAILED' ? 'FAILED_ACTION' : e.outcome} label={e.outcome.toLowerCase()} /></td>
          <td>{e.reason || <span class="sub-line">none given</span>}</td>
        </tr>,
        open === e.id && <tr key={e.id + '-d'} class="details"><td colSpan={6}>
          {e.detail && <p>{e.detail}</p>}
          <div class="before-after">
            <div><h3 class="sec">Before</h3>{e.before == null ? <p class="hint">Nothing recorded.</p> : <Json value={e.before} />}</div>
            <div><h3 class="sec">After</h3>{e.after == null ? <p class="hint">Nothing recorded.</p> : <Json value={e.after} />}</div>
          </div>
        </td></tr>,
      ])}</tbody>
    </table></div>}
  </section>;
}
