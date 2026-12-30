// Participants: people with presence and open tasks, robots with their last report, and triggers with their next run.
import { api, Outcome } from '../api';
import { PageHead, PageProps } from '../Shell';
import { ago, ask, clock, Empty, Json, notify, Problem, State, useData, useTick } from '../ui';

type Person = { id: string; name?: string; presence: string; since?: string; open: number; location?: string; capabilities: string[];
  tasks: { taskId: string; title: string; role: string; source?: string; createdAt?: string }[] };
type Robot = { id: string; type?: string; presence: string; online?: boolean; stale?: boolean; paused: boolean; task?: string; taskStatus?: string;
  reports?: number; stateAt?: string; state?: unknown; capabilities: string[]; location?: string };
type Trigger = { name: string; kind: string; target: string; on: string; paused: boolean; next?: string; last?: string; runs?: number; skipped?: number };
type Data = { people: Person[]; robots: Robot[]; triggers: Trigger[]; mayOperate: boolean };

export function Participants({ route }: PageProps) {
  useTick();
  const { data, error, reload } = useData<Data>('participants', ['participants', 'approvals']);
  const focus = route.parts[0];
  const act = async (path: string, body: unknown, done: string) => {
    try {
      const o = await api<Outcome>(path, body);
      notify(o.done ? done : o.message, o.done ? 'ok' : 'bad');
      reload();
    } catch (e: any) { notify(e.message, 'bad'); }
  };
  const reassign = async (taskId: string, from: string) => {
    const r = await ask({ title: `Reassign a task held by ${from}`, confirm: 'Reassign', reason: 'required',
      field: { label: 'To a person (their id) or a role (role:name)', placeholder: 'p-9 or role:returns-lead' } });
    if (!r) return;
    act(`tasks/${encodeURIComponent(taskId)}/reassign`, r.field.startsWith('role:') ? { role: r.field.slice(5), reason: r.reason } : { to: r.field, reason: r.reason }, 'Reassigned');
  };
  const robot = async (r: Robot, action: 'pause' | 'resume') => {
    if (action === 'resume') return act(`participants/robots/${encodeURIComponent(r.id.replace(/^robot:/, ''))}/resume`, {}, `${r.id} takes tasks again`);
    const a = await ask({ title: `Pause ${r.id}`, confirm: 'Pause', reason: 'optional',
      body: <p>It gets no new tasks. The task it has now carries on. This is also how to take it offline for service.</p> });
    if (a) act(`participants/robots/${encodeURIComponent(r.id.replace(/^robot:/, ''))}/pause`, { reason: a.reason || undefined }, `${r.id} is paused`);
  };
  const trigger = async (t: Trigger, action: 'pause' | 'resume' | 'run') => {
    if (action === 'run') {
      const a = await ask({ title: `Run ${t.name} now`, confirm: 'Run now', reason: 'optional', body: <p>Starts {t.target} once now, even if the trigger is paused.</p> });
      if (a) act(`participants/triggers/${encodeURIComponent(t.name)}/run`, { reason: a.reason || undefined }, `${t.name} ran`);
      return;
    }
    act(`participants/triggers/${encodeURIComponent(t.name)}/${action}`, {}, action === 'pause' ? `${t.name} is paused` : `${t.name} is running again`);
  };
  if (error) return <section class="page"><PageHead title="Participants" /><Problem error={error} /></section>;
  if (!data) return <section class="page"><PageHead title="Participants" /><p class="loading">Reading participants</p></section>;
  return <section class="page">
    <PageHead title="Participants" />
    <section class="block">
      <div class="block-head"><h2>People</h2></div>
      {!data.people.length ? <Empty>No people are registered to take work.</Empty> : <div class="table-wrap"><table class="grid compact">
        <thead><tr><th scope="col">Person</th><th scope="col">Presence</th><th scope="col">Can do</th><th scope="col">Open tasks</th></tr></thead>
        <tbody>{data.people.map((p) => <tr key={p.id} class={focus === p.id ? 'focus' : ''} id={`p-${p.id}`}>
          <th scope="row">{p.name || p.id}{p.name && <span class="sub-line">{p.id}</span>}</th>
          <td><State value={p.presence} />{p.since && <span class="sub-line">since {ago(p.since)}</span>}</td>
          <td class="caps">{p.capabilities.join(', ') || '–'}</td>
          <td>{!p.tasks.length ? p.open || 0 : <ul class="mini">{p.tasks.map((t) => <li key={t.taskId}>
            {t.title}<span class="sub-line">{t.role ? `${t.role}, waiting` : 'waiting'} {ago(t.createdAt).replace(' ago', '')}</span>
            {data.mayOperate && <button class="btn small" onClick={() => reassign(t.taskId, p.name || p.id)}>Reassign</button>}</li>)}</ul>}</td>
        </tr>)}</tbody>
      </table></div>}
    </section>
    <section class="block">
      <div class="block-head"><h2>Robots</h2></div>
      {!data.robots.length ? <Empty>No robots are registered.</Empty> : <div class="table-wrap"><table class="grid compact">
        <thead><tr><th scope="col">Robot</th><th scope="col">State</th><th scope="col">Task</th><th scope="col">Last report</th><th scope="col"><span class="sr">Actions</span></th></tr></thead>
        <tbody>{data.robots.map((r) => <tr key={r.id} class={focus === r.id ? 'focus' : ''}>
          <th scope="row">{r.id}{r.type && <span class="sub-line">{r.type}</span>}</th>
          <td>{r.paused ? <State value="paused" /> : r.online === false ? <State value="offline" /> : r.stale ? <State value="BUSY" label="no recent report" /> : <State value="AVAILABLE" label="online" />}</td>
          <td>{r.task ? <>{r.task}<span class="sub-line">{r.taskStatus?.toLowerCase()}</span></> : '–'}</td>
          <td>{r.stateAt ? <details><summary title={clock(r.stateAt)}>{ago(r.stateAt)}, {r.reports} reports</summary><Json value={r.state} /></details> : '–'}</td>
          <td class="actions">{data.mayOperate && (r.paused
            ? <button class="btn" onClick={() => robot(r, 'resume')}>Resume</button>
            : <button class="btn" onClick={() => robot(r, 'pause')}>Pause</button>)}</td>
        </tr>)}</tbody>
      </table></div>}
    </section>
    <section class="block">
      <div class="block-head"><h2>Triggers</h2></div>
      {!data.triggers.length ? <Empty>No triggers start work in this application.</Empty> : <div class="table-wrap"><table class="grid compact">
        <thead><tr><th scope="col">Trigger</th><th scope="col">When</th><th scope="col">Starts</th><th scope="col">State</th><th scope="col">Next run</th><th scope="col"><span class="sr">Actions</span></th></tr></thead>
        <tbody>{data.triggers.map((t) => <tr key={t.name}>
          <th scope="row">{t.name}</th><td>{t.on}</td><td>{t.target}</td>
          <td><State value={t.paused ? 'paused' : 'active'} label={t.paused ? 'paused' : 'on'} />{t.runs != null && <span class="sub-line">{t.runs} runs, {t.skipped} skipped</span>}</td>
          <td title={clock(t.next)}>{t.next ? clock(t.next) : t.kind === 'EVENT' ? 'on each event' : '–'}</td>
          <td class="actions">{data.mayOperate && <>
            {t.paused ? <button class="btn" onClick={() => trigger(t, 'resume')}>Resume</button> : <button class="btn" onClick={() => trigger(t, 'pause')}>Pause</button>}
            {t.kind === 'SCHEDULE' && <button class="btn" onClick={() => trigger(t, 'run')}>Run now</button>}</>}</td>
        </tr>)}</tbody>
      </table></div>}
    </section>
  </section>;
}
