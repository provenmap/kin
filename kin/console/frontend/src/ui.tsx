// Shared pieces: data loading that follows live changes, times, state labels, the reason dialog and notices.
import { ComponentChildren } from 'preact';
import { useCallback, useEffect, useRef, useState } from 'preact/hooks';
import { api, onChanges } from './api';

/** Loads `path` and loads it again when one of `topics` changes on the server (at most every 800 ms). */
export function useData<T>(path: string | null, topics: string[] = [], deps: unknown[] = []) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const seq = useRef(0);
  const load = useCallback(async () => {
    if (!path) return;
    const n = ++seq.current;
    setLoading(true);
    try {
      const d = await api<T>(path);
      if (n === seq.current) { setData(d); setError(null); }
    } catch (e: any) {
      if (n === seq.current) setError(e.message);
    } finally {
      if (n === seq.current) setLoading(false);
    }
  }, [path, ...deps]);
  useEffect(() => { setData(null); load(); }, [load]);
  useEffect(() => {
    if (!topics.length) return;
    let t: number | undefined;
    const stop = onChanges((list) => {
      if (!list.some((c) => topics.includes(c.topic))) return;
      clearTimeout(t);
      t = window.setTimeout(load, 800);
    });
    // Without clearing the timer, moving to another item would show it the data of the one before.
    return () => { stop(); clearTimeout(t); };
  }, [load, topics.join(',')]);
  return { data, error, loading, reload: load, setData };
}

/** True when a key press is meant for a field or dialog, not for page shortcuts. */
export function inField(e: KeyboardEvent): boolean {
  const t = e.target as HTMLElement | null;
  return !!(t && typeof t.closest === 'function' && t.closest('input, textarea, select, dialog, [contenteditable]'));
}

/** Re-renders every `ms`, for times shown relative to now. */
export function useTick(ms = 15000) {
  const [, set] = useState(0);
  useEffect(() => { const t = setInterval(() => set((x) => x + 1), ms); return () => clearInterval(t); }, [ms]);
}

export function ago(at?: string | null): string {
  if (!at) return '';
  const s = Math.round((Date.now() - new Date(at).getTime()) / 1000);
  if (s < 45) return 'just now';
  if (s < 3600) return `${Math.round(s / 60)} min ago`;
  if (s < 86400) return `${Math.round(s / 3600)} h ago`;
  return new Date(at).toISOString().slice(0, 10);
}

export function timeLeft(deadline?: string | null): { text: string; urgent: boolean } | null {
  if (!deadline) return null;
  const s = Math.round((new Date(deadline).getTime() - Date.now()) / 1000);
  if (s <= 0) return { text: 'past its deadline', urgent: true };
  const text = s < 3600 ? `${Math.max(1, Math.round(s / 60))} min left` : s < 86400 ? `${Math.round(s / 3600)} h left` : `${Math.round(s / 86400)} days left`;
  return { text, urgent: s < 900 };
}

export function clock(at?: string | null) {
  if (!at) return '';
  const d = new Date(at);
  return d.toLocaleString(undefined, { hour: '2-digit', minute: '2-digit', day: 'numeric', month: 'short' });
}

const STATE_MARK: Record<string, [string, string]> = {
  RUNNING: ['▶', 'run'], COMPLETED: ['✓', 'ok'], FAILED: ['✕', 'bad'], CANCELLED: ['⊘', 'muted'], COMPENSATING: ['↺', 'warn'],
  running: ['▶', 'run'], completed: ['✓', 'ok'], failed: ['✕', 'bad'], cancelled: ['⊘', 'muted'], 'handed off': ['⇢', 'muted'],
  paused: ['❚❚', 'warn'], active: ['▶', 'ok'], AVAILABLE: ['●', 'ok'], BUSY: ['◐', 'warn'], AWAY: ['○', 'muted'], OFFLINE: ['○', 'muted'],
  faulted: ['✕', 'bad'], offline: ['○', 'muted'], DONE: ['✓', 'ok'], REFUSED: ['⊘', 'bad'], FAILED_ACTION: ['✕', 'bad'],
};

/** A state with a mark and a word, so it never depends on colour alone. */
export function State({ value, label }: { value: string; label?: string }) {
  const [mark, tone] = STATE_MARK[value] || ['•', 'muted'];
  return <span class={`state ${tone}`}><span aria-hidden="true">{mark}</span> {label || value.toLowerCase().replace(/_/g, ' ')}</span>;
}

export function Empty({ children }: { children: ComponentChildren }) {
  return <p class="empty">{children}</p>;
}

export function Problem({ error }: { error: string | null }) {
  return error ? <p class="problem" role="alert">{error}</p> : null;
}

export function Json({ value }: { value: unknown }) {
  return <pre class="json">{typeof value === 'string' ? value : JSON.stringify(value, null, 2)}</pre>;
}

// ------------------------------------------------------------------------------------------- notices

type Notice = { id: number; text: string; tone: 'ok' | 'bad' };
let pushNotice: (n: Notice) => void = () => {};
let noticeSeq = 0;

export function notify(text: string, tone: 'ok' | 'bad' = 'ok') {
  pushNotice({ id: ++noticeSeq, text, tone });
}

export function Notices() {
  const [list, setList] = useState<Notice[]>([]);
  useEffect(() => {
    pushNotice = (n) => {
      setList((l) => [...l.slice(-3), n]);
      setTimeout(() => setList((l) => l.filter((x) => x.id !== n.id)), n.tone === 'bad' ? 9000 : 4500);
    };
  }, []);
  return <div class="notices" role="status" aria-live="polite">
    {list.map((n) => <div key={n.id} class={`notice ${n.tone}`}>{n.text}</div>)}
  </div>;
}

// ------------------------------------------------------------------------------------------- dialog

export type AskOptions = {
  title: string;
  body?: ComponentChildren;
  confirm: string;
  tone?: 'ok' | 'bad' | 'plain';
  reason?: 'required' | 'optional' | 'none';
  reasonLabel?: string;
  typeToConfirm?: string;
  field?: { label: string; placeholder?: string; options?: string[] };
};
export type AskResult = { reason: string; field: string } | null;

let openAsk: (o: AskOptions, done: (r: AskResult) => void) => void = () => {};

/** Asks for a confirmation, a reason or a value. Resolves to null when cancelled. */
export function ask(o: AskOptions): Promise<AskResult> {
  return new Promise((resolve) => openAsk(o, resolve));
}

export function Dialog() {
  const [state, setState] = useState<{ o: AskOptions; done: (r: AskResult) => void } | null>(null);
  const [reason, setReason] = useState('');
  const [field, setField] = useState('');
  const [typed, setTyped] = useState('');
  const ref = useRef<HTMLDialogElement>(null);
  const back = useRef<Element | null>(null);
  useEffect(() => {
    openAsk = (o, done) => {
      back.current = document.activeElement;
      setReason(''); setField(o.field?.options?.[0] || ''); setTyped('');
      setState({ o, done });
    };
  }, []);
  useEffect(() => {
    if (state && ref.current && !ref.current.open) ref.current.showModal();
  }, [state]);
  if (!state) return null;
  const { o } = state;
  const needReason = o.reason === 'required';
  const ok = (!needReason || reason.trim().length > 0) && (!o.typeToConfirm || typed === o.typeToConfirm)
    && (!o.field || field.trim().length > 0);
  const close = (r: AskResult) => {
    ref.current?.close();
    setState(null);
    state.done(r);
    (back.current as HTMLElement | null)?.focus?.();
  };
  return <dialog ref={ref} class="dialog" onCancel={(e) => { e.preventDefault(); close(null); }} aria-labelledby="dlg-title">
    <form method="dialog" onSubmit={(e) => { e.preventDefault(); if (ok) close({ reason: reason.trim(), field: field.trim() }); }}>
      <h2 id="dlg-title">{o.title}</h2>
      {o.body && <div class="dlg-body">{o.body}</div>}
      {o.field && (o.field.options
        ? <label class="fld">{o.field.label}
            <select value={field} onChange={(e) => setField((e.target as HTMLSelectElement).value)}>
              {o.field.options.map((x) => <option key={x} value={x}>{x}</option>)}
            </select></label>
        : <label class="fld">{o.field.label}
            <input value={field} placeholder={o.field.placeholder} autoFocus onInput={(e) => setField((e.target as HTMLInputElement).value)} /></label>)}
      {o.reason !== 'none' && <label class="fld">{o.reasonLabel || (needReason ? 'Reason (goes in the audit log)' : 'Note (optional)')}
        <textarea rows={2} value={reason} autoFocus={!o.field} onInput={(e) => setReason((e.target as HTMLTextAreaElement).value)}
          onKeyDown={(e) => { if (e.key === 'Enter' && (e.metaKey || e.ctrlKey) && ok) close({ reason: reason.trim(), field: field.trim() }); }} />
      </label>}
      {o.typeToConfirm && <label class="fld">Type <b>{o.typeToConfirm}</b> to confirm
        <input value={typed} onInput={(e) => setTyped((e.target as HTMLInputElement).value)} autoComplete="off" spellcheck={false} /></label>}
      <div class="dlg-actions">
        <button type="button" class="btn" onClick={() => close(null)}>Cancel</button>
        <button type="submit" class={`btn ${o.tone === 'bad' ? 'danger' : 'primary'}`} disabled={!ok}>{o.confirm}</button>
      </div>
    </form>
  </dialog>;
}
