// The small fields the step forms are made of. Each shows a value the way a person reads it (2 minutes, "is at most")
// and writes it the way the spec needs it (PT2M, <=). What a field cannot show, it leaves as text to edit.
import { ComponentChildren } from 'preact';
import { useEffect, useId, useRef, useState } from 'preact/hooks';
import { Arg, parseArgs, parseDuration, parseTests, readValue, Test, Unit, writeArgs, writeDuration, writeTests, writeValue, Op } from './specEdit';

export function Row({ label, help, children }: { label: string; help?: ComponentChildren; children: ComponentChildren }) {
  return <div class="se-row"><label class="se-field"><span>{label}</span>{children}</label>{help && <p class="sf-help">{help}</p>}</div>;
}

export function Group({ label, help, children }: { label: string; help?: ComponentChildren; children: ComponentChildren }) {
  return <fieldset class="se-group"><legend>{label}</legend>{help && <p class="sf-help">{help}</p>}{children}</fieldset>;
}

/** Text that is written as it is typed, and shown again from the value only once the person leaves the field. */
export function Text({ value, onValue, read = (v) => v, write = (v) => v, options, label, area, placeholder, id }: {
  value: string | undefined; onValue: (v: string) => void; read?: (v: string) => string; write?: (v: string) => string;
  options?: string[]; label?: string; area?: boolean; placeholder?: string; id?: string;
}) {
  const [typed, setTyped] = useState<string | null>(null);
  const list = useId();
  const common = {
    id, 'aria-label': label, placeholder, value: typed ?? read(value || ''), onBlur: () => setTyped(null),
    onInput: (e: Event) => { const v = (e.target as HTMLInputElement).value; setTyped(v); onValue(write(v)); },
  };
  if (area) return <textarea rows={3} {...common} />;
  return <><input {...common} spellcheck={false} autocomplete="off" list={options?.length ? list : undefined} />
    {options && options.length > 0 && <datalist id={list}>{options.map((o) => <option key={o} value={o} />)}</datalist>}</>;
}

/** A choice from a list. A value that is not on the list stays visible, so opening a form never changes a step. */
export function Pick({ value, options, onValue, none, label }: {
  value: string | undefined; options: [string, string][]; onValue: (v: string | undefined) => void; none?: string; label?: string;
}) {
  const known = !value || options.some(([v]) => v === value);
  return <select aria-label={label} value={value || ''} onChange={(e) => onValue((e.target as HTMLSelectElement).value || undefined)}>
    {(none || !value) && <option value="">{none || 'Choose…'}</option>}
    {!known && <option value={value}>{value} (not found)</option>}
    {options.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
  </select>;
}

export function Num({ value, onValue, min = 1, label }: { value: number | undefined; onValue: (n: number | undefined) => void; min?: number; label: string }) {
  return <input class="se-num" type="number" min={min} step="1" aria-label={label} value={value ?? ''} onInput={(e) => {
    const t = (e.target as HTMLInputElement).value;
    const n = Math.floor(Number(t));
    if (t === '') onValue(undefined); else if (n >= min) onValue(n);
  }} />;
}

const UNITS: [Unit, string][] = [['S', 'seconds'], ['M', 'minutes'], ['H', 'hours'], ['D', 'days']];

export function Duration({ value, onValue, label }: { value: string | undefined; onValue: (v: string | undefined) => void; label: string }) {
  const parsed = value ? parseDuration(value) : null;
  const [unit, setUnit] = useState<Unit>(parsed?.unit || 'M');
  useEffect(() => { if (parsed) setUnit(parsed.unit); }, [value]);
  if (value && !parsed) return <Text label={label} value={value} onValue={(v) => onValue(v || undefined)} />;
  return <span class="se-inline">
    <Num label={label} value={parsed?.n} onValue={(n) => onValue(n ? writeDuration(n, unit) : undefined)} />
    <select aria-label={`${label}, unit`} value={unit} onChange={(e) => {
      const u = (e.target as HTMLSelectElement).value as Unit;
      setUnit(u);
      if (parsed) onValue(writeDuration(parsed.n, u));
    }}>{UNITS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}</select>
  </span>;
}

const OPS: [Op, string][] = [['=', 'is'], ['!=', 'is not'], ['<=', 'is at most'], ['<', 'is less than'], ['>=', 'is at least'], ['>', 'is more than']];

/** Rows held here while they are typed, since a half-typed row does not read back from the spec. */
function useRows<T>(value: string | undefined, parse: (v: string | undefined) => T[] | null, write: (rows: T[]) => string | undefined,
  onValue: (v: string | undefined) => void) {
  const last = useRef(value);
  const [rows, setRows] = useState<T[] | null>(() => parse(value));
  // Undo, or an edit elsewhere, changed the value: read it again.
  if (value !== last.current) { last.current = value; const p = parse(value); setRows(p); }
  return { rows, set: (r: T[]) => { last.current = write(r); setRows(r); onValue(last.current); } };
}

/** A condition: "input.amount is at most 50", more of them joined by "and", or any expression as text. */
export function Condition({ value, onValue, fields, label }: {
  value: string | undefined; onValue: (v: string | undefined) => void; fields: string[]; label: string;
}) {
  const blank = (t: Test) => !t.field && !t.value;
  const { rows, set } = useRows<Test>(value, parseTests, (r) => writeTests(r.filter((t) => !blank(t))) || undefined, onValue);
  const [asText, setAsText] = useState(false);
  const canRow = parseTests(value) !== null;
  if (asText || !rows) return <div class="se-cond">
    <Text label={label} area value={value} onValue={(v) => onValue(v || undefined)} />
    <p class="sf-help">An expression over input and state. {canRow && <button type="button" class="linkish" onClick={() => setAsText(false)}>Edit as fields</button>}</p>
  </div>;
  const list = rows.length ? rows : [{ field: '', op: '=' as Op, value: '' }];
  const put = (i: number, t: Partial<Test>) => set(list.map((x, j) => (j === i ? { ...x, ...t } : x)));
  return <div class="se-cond">
    {list.map((t, i) => <div class="se-test" key={i}>
      {i > 0 && <span class="se-and">and</span>}
      <Text label={`${label}: value to look at`} placeholder="a field" value={t.field} options={fields} onValue={(field) => put(i, { field })} />
      <select aria-label={`${label}: comparison`} value={t.op} onChange={(e) => put(i, { op: (e.target as HTMLSelectElement).value as Op })}>
        {OPS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
      </select>
      <Text label={`${label}: compared with`} placeholder="a number or text" value={t.value} read={readValue} write={writeValue} onValue={(v) => put(i, { value: v })} />
      {list.length > 1 && <button type="button" class="btn ghost small" aria-label="Remove this comparison" onClick={() => set(list.filter((_, j) => j !== i))}>✕</button>}
    </div>)}
    <p class="se-links"><button type="button" class="linkish" onClick={() => set([...list, { field: '', op: '=', value: '' }])}>And also…</button>
      <button type="button" class="linkish" onClick={() => setAsText(true)}>Edit as text</button></p>
  </div>;
}

type From = 'field' | 'fixed' | 'formula';
const FIELD = /^(input|state|instance)(\.[A-Za-z_$][\w$]*)+$/;
const FIXED = /^(-?\d+(\.\d+)?|true|false|'[^'\\]*'|"([^"\\]|\\.)*")$/;
const fromOf = (v: string): From => (!v || FIELD.test(v) ? 'field' : FIXED.test(v) ? 'fixed' : 'formula');

export type Param = { name: string; type?: string | null; required?: boolean; description?: string };

/** What a step is given: a row for each input it is known to take, and for any other the spec names. */
export function Inputs({ value, onValue, params, fields, label }: {
  value: string | undefined; onValue: (v: string | undefined) => void; params: Param[]; fields: string[]; label: string;
}) {
  const { rows, set } = useRows<Arg & { from?: From }>(value, parseArgs, writeArgs, onValue);
  const [asText, setAsText] = useState(false);
  const canRow = parseArgs(value) !== null;
  if (asText || !rows) return <div class="se-cond">
    <Text label={label} area value={value} onValue={(v) => onValue(v || undefined)} />
    <p class="sf-help">An expression over input and state. {canRow && <button type="button" class="linkish" onClick={() => setAsText(false)}>Edit as fields</button>}</p>
  </div>;
  const missing = params.filter((p) => !rows.some((r) => r.key === p.name)).map((p) => ({ key: p.name, value: '' }) as Arg & { from?: From });
  const list = [...rows, ...missing];
  const put = (i: number, a: Partial<Arg & { from?: From }>) => set(list.map((x, j) => (j === i ? { ...x, ...a } : x)));
  return <div class="se-inputs">
    {list.map((a, i) => {
      const p = params.find((x) => x.name === a.key);
      const from = a.from || fromOf(a.value);
      return <div key={i} class="se-input">
        {p ? <span class="se-key" title={p.description}>{a.key}{p.required && <em> required</em>}</span>
          : <Text label="Input name" placeholder="name" value={a.key} onValue={(key) => put(i, { key })} />}
        <select aria-label={`${a.key || 'Input'} comes from`} value={from} onChange={(e) => put(i, { from: (e.target as HTMLSelectElement).value as From })}>
          <option value="field">Field</option><option value="fixed">Fixed value</option><option value="formula">Formula</option>
        </select>
        {from === 'fixed' ? <Text label={`${a.key || 'Input'}: value`} value={a.value} read={readValue} write={writeValue} onValue={(v) => put(i, { value: v, from })} />
          : <Text label={`${a.key || 'Input'}: ${from}`} placeholder={from === 'field' ? 'input.orderId' : 'input.amount * 2'} options={from === 'field' ? fields : undefined}
            value={a.value} onValue={(v) => put(i, { value: v.trim(), from })} />}
        {!p && <button type="button" class="btn ghost small" aria-label={`Remove ${a.key || 'this input'}`} onClick={() => set(list.filter((_, j) => j !== i))}>✕</button>}
      </div>;
    })}
    <p class="se-links"><button type="button" class="linkish" onClick={() => set([...list, { key: '', value: '' }])}>Add an input</button>
      <button type="button" class="linkish" onClick={() => setAsText(true)}>Edit as text</button></p>
  </div>;
}
