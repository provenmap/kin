// A form built from a JSON schema: one field per property, the original value beside any field that was changed.
// Objects and arrays are edited as JSON. Without a schema, every argument is a field of its own kind.
import { useState } from 'preact/hooks';

type Schema = { type?: string | string[]; properties?: Record<string, Schema>; enum?: unknown[]; description?: string;
  required?: string[]; minimum?: number; maximum?: number; title?: string };

export function SchemaForm({ schema, value, onChange }: { schema?: Schema | null; value: Record<string, unknown>;
  onChange: (v: Record<string, unknown>, valid: boolean) => void }) {
  const props = schema?.properties || Object.fromEntries(Object.keys(value).map((k) => [k, guess(value[k])]));
  const [draft, setDraft] = useState<Record<string, unknown>>({ ...value });
  const [bad, setBad] = useState<Record<string, string>>({});
  const set = (k: string, v: unknown, err?: string) => {
    const next = { ...draft, [k]: v };
    const nextBad = { ...bad };
    if (err) nextBad[k] = err; else delete nextBad[k];
    for (const r of schema?.required || []) if (next[r] === undefined || next[r] === '') nextBad[r] = 'Required';
    setDraft(next); setBad(nextBad);
    onChange(next, Object.keys(nextBad).length === 0);
  };
  return <div class="schema-form">
    {Object.entries(props).map(([k, s]) => {
      const changed = JSON.stringify(draft[k]) !== JSON.stringify(value[k]);
      const type = Array.isArray(s.type) ? s.type.find((t) => t !== 'null') : s.type;
      const id = `arg-${k}`;
      let input;
      if (s.enum) {
        input = <select id={id} value={String(draft[k] ?? '')} onChange={(e) => set(k, coerce((e.target as HTMLSelectElement).value, s))}>
          {s.enum.map((o) => <option key={String(o)} value={String(o)}>{String(o)}</option>)}</select>;
      } else if (type === 'boolean') {
        input = <input id={id} type="checkbox" checked={!!draft[k]} onChange={(e) => set(k, (e.target as HTMLInputElement).checked)} />;
      } else if (type === 'number' || type === 'integer') {
        input = <input id={id} type="number" inputMode="decimal" step={type === 'integer' ? 1 : 'any'} value={draft[k] as number ?? ''}
          onInput={(e) => {
            const raw = (e.target as HTMLInputElement).value;
            const n = Number(raw);
            const err = raw === '' ? undefined : Number.isNaN(n) ? 'Not a number'
              : type === 'integer' && !Number.isInteger(n) ? 'A whole number'
              : s.minimum !== undefined && n < s.minimum ? `At least ${s.minimum}`
              : s.maximum !== undefined && n > s.maximum ? `At most ${s.maximum}` : undefined;
            set(k, raw === '' ? undefined : n, err);
          }} />;
      } else if (type === 'object' || type === 'array') {
        input = <textarea id={id} rows={3} class="mono" value={JSON.stringify(draft[k] ?? (type === 'array' ? [] : {}), null, 1)}
          onInput={(e) => { try { set(k, JSON.parse((e.target as HTMLTextAreaElement).value)); } catch { set(k, draft[k], 'Not valid JSON'); } }} />;
      } else {
        input = <input id={id} value={String(draft[k] ?? '')} onInput={(e) => set(k, (e.target as HTMLInputElement).value)} />;
      }
      return <div key={k} class={`sf-row${changed ? ' changed' : ''}${bad[k] ? ' invalid' : ''}`}>
        <label for={id}>{s.title || k}{(schema?.required || []).includes(k) && <span class="req" aria-label="required">*</span>}</label>
        {input}
        {s.description && <span class="sf-help">{s.description}</span>}
        {bad[k] && <span class="sf-err" role="alert">{bad[k]}</span>}
        {changed && !bad[k] && <span class="sf-was">was {JSON.stringify(value[k])}</span>}
      </div>;
    })}
  </div>;
}

function guess(v: unknown): Schema {
  if (typeof v === 'number') return { type: 'number' };
  if (typeof v === 'boolean') return { type: 'boolean' };
  if (Array.isArray(v)) return { type: 'array' };
  if (v && typeof v === 'object') return { type: 'object' };
  return { type: 'string' };
}

function coerce(raw: string, s: Schema): unknown {
  const hit = s.enum?.find((o) => String(o) === raw);
  return hit === undefined ? raw : hit;
}
