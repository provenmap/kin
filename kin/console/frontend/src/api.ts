// The console API client. Every request that changes something sends the session's CSRF token.

export type Me = {
  id: string; name: string; csrf: string; title: string; auth: string; showPayloads: boolean;
  grants: { role: string; scope: string }[];
  can: { approve: boolean; operate: boolean; policy: boolean; admin: boolean };
};

export class ApiError extends Error {
  constructor(public status: number, message: string) { super(message); }
}

let csrf = '';
export function setCsrf(token: string) { csrf = token; }

export async function api<T = any>(path: string, body?: unknown, method?: string): Promise<T> {
  const m = method || (body === undefined ? 'GET' : 'POST');
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (m !== 'GET') { headers['Content-Type'] = 'application/json'; headers['X-CSRF-Token'] = csrf; }
  const r = await fetch(`api/v1/${path}`, { method: m, headers, credentials: 'same-origin',
    body: body === undefined ? (m === 'GET' ? undefined : '{}') : JSON.stringify(body) });
  const text = await r.text();
  let data: any = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = { error: text }; }
  if (!r.ok) {
    if (r.status === 401 && !path.startsWith('auth/')) window.dispatchEvent(new CustomEvent('signed-out'));
    throw new ApiError(r.status, data?.error || `${r.status} ${r.statusText}`);
  }
  return data as T;
}

/** The outcome every control returns. */
export type Outcome = { done: boolean; message: string; after?: unknown };

export type Change = { topic: string; id: string; kind: string };
type Listener = (changes: Change[]) => void;
const listeners = new Set<Listener>();
let source: EventSource | null = null;

/** Live changes from the server. Pages refetch what they show when their topic changes. */
export function onChanges(l: Listener): () => void {
  listeners.add(l);
  if (!source) {
    source = new EventSource('api/v1/stream');
    source.onmessage = (ev) => {
      try {
        const list = JSON.parse(ev.data) as Change[];
        for (const fn of listeners) fn(list);
      } catch { /* a heartbeat */ }
    };
  }
  return () => { listeners.delete(l); };
}

export function closeStream() { source?.close(); source = null; }
