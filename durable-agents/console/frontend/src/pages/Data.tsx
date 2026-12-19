// Data: erase everything stored about one data subject. The page first shows what goes, then asks for the subject
// id typed out and a reason.
import { useState } from 'preact/hooks';
import { api, Outcome } from '../api';
import { link } from '../router';
import { PageHead, PageProps } from '../Shell';
import { ask, notify, Problem, State } from '../ui';

type Preview = { subjectId: string; payloads: number; instances: { id: string; workflowId: string; status: string }[]; sessions: string[] };

export function Data(_: PageProps) {
  const [subject, setSubject] = useState('');
  const [preview, setPreview] = useState<Preview | null>(null);
  const [error, setError] = useState<string | null>(null);
  const look = async (e?: Event) => {
    e?.preventDefault();
    if (!subject.trim()) return;
    setError(null);
    try { setPreview(await api<Preview>(`subjects/${encodeURIComponent(subject.trim())}/preview`)); }
    catch (x: any) { setPreview(null); setError(x.message); }
  };
  const erase = async () => {
    if (!preview) return;
    const r = await ask({ title: `Erase ${preview.subjectId}`, confirm: 'Erase', tone: 'bad', reason: 'required', typeToConfirm: preview.subjectId,
      body: <p>Deletes the stored text of {preview.payloads < 0 ? 'every payload' : `${preview.payloads} payload${preview.payloads === 1 ? '' : 's'}`}: prompts,
        replies, tool arguments and results, and workflow documents. The journal keeps only ids and hashes, so history stays readable without the text. This cannot be undone.</p> });
    if (!r) return;
    try {
      const o = await api<Outcome>(`subjects/${encodeURIComponent(preview.subjectId)}/erase`, { confirmation: preview.subjectId, reason: r.reason });
      notify(o.message, o.done ? 'ok' : 'bad');
      look();
    } catch (x: any) { notify(x.message, 'bad'); }
  };
  return <section class="page data">
    <PageHead title="Erase a data subject" />
    <p class="lede">For a request to delete someone's data. Enter the subject id the application gives turns and workflows, such as a customer id.</p>
    <form class="filters" onSubmit={look}>
      <label>Subject id <input value={subject} onInput={(e) => setSubject((e.target as HTMLInputElement).value)} autoComplete="off" spellcheck={false} /></label>
      <button class="btn" type="submit" disabled={!subject.trim()}>Show what would be erased</button>
    </form>
    <Problem error={error} />
    {preview && <section class="block">
      <div class="block-head"><h2>{preview.subjectId}</h2></div>
      <dl class="facts small">
        <div><dt>Stored payloads</dt><dd>{preview.payloads < 0 ? 'The payload store cannot count them' : preview.payloads}</dd></div>
        <div><dt>Workflow instances</dt><dd>{preview.instances.length}</dd></div>
        <div><dt>Agent sessions</dt><dd>{preview.sessions.length}</dd></div>
      </dl>
      {preview.instances.length > 0 && <><h3 class="sec">Instances</h3><ul class="rows">{preview.instances.map((i) => <li key={i.id}>
        <a href={link('workflows', i.id)} class="mono">{i.id}</a><span class="meta">{i.workflowId}</span><State value={i.status} /></li>)}</ul></>}
      {preview.sessions.length > 0 && <><h3 class="sec">Sessions</h3><ul class="rows">{preview.sessions.map((s) => <li key={s} class="mono">{s.replace('|', ' / ')}</li>)}</ul></>}
      <p class="hint">Instances and sessions are those this console has seen; the payload count covers everything stored.</p>
      {preview.payloads === 0 ? <p class="state ok">✓ Nothing is stored for this subject.</p>
        : <div class="dlg-actions"><button class="btn danger" onClick={erase}>Erase</button></div>}
    </section>}
  </section>;
}
