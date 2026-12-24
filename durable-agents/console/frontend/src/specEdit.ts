// Changes to a workflow spec, as functions that return a new spec. The editor's forms call these, so every rule about
// what else must change (who pointed at a removed step, the join a parallel step needs) lives here and is tested in
// test/specEdit.test.ts. Anything a function does not know about is kept as it was.

export type Branch = { when: string; next: string };
export type SpecNode = {
  id: string; type: string; name?: string; next?: string; onError?: string; compensate?: string; otherwise?: string;
  branches?: Branch[]; paths?: string[]; join?: string;
  [k: string]: unknown;
};
export type Spec = { id: string; name?: string; description?: string; start: string; nodes: SpecNode[]; [k: string]: unknown };

/** Where a line leaves a step: its next step, a decision's branch, a parallel path and so on. */
export type Slot = 'start' | 'next' | 'otherwise' | 'onError' | 'compensate' | `branch:${number}` | `path:${number}`;

/** Steps whose work can be undone, retried and timed out: they call something outside the engine. */
export const CALLING = ['agent', 'tool', 'human', 'task', 'external', 'timer', 'event', 'subflow', 'plan'];
export const ENDS = ['end', 'fail'];

// ------------------------------------------------------------------------------------------- steps

export function node(spec: Spec, id: string | null | undefined): SpecNode | undefined {
  return spec.nodes.find((n) => n.id === id);
}

/** Sets fields of one step; a field set to undefined is removed. */
export function patch(spec: Spec, id: string, fields: Partial<SpecNode>): Spec {
  return { ...spec, nodes: spec.nodes.map((n) => (n.id === id ? clean({ ...n, ...fields }) : n)) };
}

export function clean<T extends object>(o: T): T {
  return Object.fromEntries(Object.entries(o).filter(([, v]) => v !== undefined)) as T;
}

export const KINDS = ['person', 'agent', 'robot'];
export type AssignTo = { capability?: string; kinds?: string[]; when?: string };

/** Who may take a task. The engine reads a task without kinds as one for people only. */
export function kindsOf(assign: AssignTo): string[] {
  return assign.kinds?.length ? assign.kinds : ['person'];
}

/** Lets a kind take the task, or stops it. The last kind stays, because a task without any would mean people. */
export function allowKind(assign: AssignTo, kind: string, on: boolean): AssignTo {
  const now = KINDS.filter((k) => (k === kind ? on : kindsOf(assign).includes(k)));
  return now.length ? { ...assign, kinds: now } : assign;
}

export function targetOf(spec: Spec, from: string, slot: Slot): string | undefined {
  if (slot === 'start') return spec.start;
  const n = node(spec, from);
  if (!n) return undefined;
  const [kind, i] = slot.split(':');
  if (kind === 'branch') return n.branches?.[Number(i)]?.next;
  if (kind === 'path') return n.paths?.[Number(i)];
  return n[kind] as string | undefined;
}

export function retarget(spec: Spec, from: string, slot: Slot, to: string | undefined): Spec {
  if (slot === 'start') return to ? { ...spec, start: to } : spec;
  const n = node(spec, from);
  if (!n) return spec;
  const [kind, i] = slot.split(':');
  if (kind === 'branch') return patch(spec, from, { branches: n.branches?.map((b, x) => (x === Number(i) ? { ...b, next: to! } : b)) });
  if (kind === 'path') return patch(spec, from, { paths: n.paths?.map((p, x) => (x === Number(i) ? to! : p)) });
  return patch(spec, from, { [kind]: to });
}

/** Every line that leads to a step. */
export function linesTo(spec: Spec, id: string): { from: string; slot: Slot }[] {
  const out: { from: string; slot: Slot }[] = spec.start === id ? [{ from: '', slot: 'start' }] : [];
  for (const n of spec.nodes) {
    for (const k of ['next', 'otherwise', 'onError', 'compensate'] as const) if (n[k] === id) out.push({ from: n.id, slot: k });
    n.branches?.forEach((b, i) => { if (b.next === id) out.push({ from: n.id, slot: `branch:${i}` }); });
    n.paths?.forEach((p, i) => { if (p === id) out.push({ from: n.id, slot: `path:${i}` }); });
  }
  return out;
}

/** An id from a name: letters, digits and '_', since later steps read the result as state.<id>. */
export function idFor(spec: Spec, name: string): string {
  let base = name.toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 32) || 'step';
  if (/^[0-9]/.test(base)) base = `step_${base}`;
  const taken = new Set(spec.nodes.map((n) => n.id));
  let id = base;
  for (let i = 2; taken.has(id); i++) id = `${base}_${i}`;
  return id;
}

/**
 * Puts a new step on a line: what the line led to comes after it. A parallel step also gets the join it needs and two
 * empty paths; an end or a failure has nothing after it, so the line stops there.
 */
export function insert(spec: Spec, from: string, slot: Slot, type: string, name: string): { spec: Spec; id: string } {
  const after = targetOf(spec, from, slot);
  const id = idFor(spec, name);
  const added: SpecNode[] = [];
  const base: SpecNode = { id, type, name: name.trim() || undefined };
  if (ENDS.includes(type) || slot === 'compensate') added.push(base);
  else if (type === 'decision') added.push({ ...base, branches: [{ when: '', next: after! }], otherwise: after });
  else if (type === 'parallel') {
    const grown: Spec = { ...spec, nodes: [...spec.nodes, base] };
    const join = idFor(grown, `${name} join`);
    grown.nodes.push({ id: join, type: 'join' });
    const one = idFor(grown, `${name} first`);
    grown.nodes.push({ id: one, type: 'tool' });
    const two = idFor(grown, `${name} second`);
    added.push({ ...base, paths: [one, two], join }, { id: one, type: 'tool', name: 'First', next: join },
      { id: two, type: 'tool', name: 'Second', next: join }, { id: join, type: 'join', next: after });
  } else added.push({ ...base, ...DEFAULTS[type], next: after });
  const at = spec.nodes.findIndex((n) => n.id === from);
  const nodes = [...spec.nodes.slice(0, at + 1), ...added.map(clean), ...spec.nodes.slice(at + 1)];
  return { spec: retarget({ ...spec, nodes }, from, slot, id), id };
}

const DEFAULTS: Record<string, Partial<SpecNode>> = {
  agent: { session: 'step' },
  timer: { duration: 'PT1M' },
  task: { assignTo: { capability: '', kinds: ['person'] } },
  plan: { allow: { tools: [] }, limits: { maxSteps: 6, maxPlanAttempts: 2 } },
};

/**
 * Removes a step. Lines that led to it lead to the step after it; error and undo lines to it are dropped, and so is a
 * parallel path that held only this step. A parallel step goes with its join and the steps on its paths, and an undo
 * step goes with the last step it undoes, since neither can run without the other. {@code also} lists those. Returns
 * why not when nothing could take the step's place.
 */
export function remove(spec: Spec, id: string): { spec: Spec; also: string[] } | { problem: string } {
  const n = node(spec, id);
  if (!n) return { spec, also: [] };
  const owner = n.type === 'join' && spec.nodes.find((x) => x.join === id);
  if (owner) return { problem: `This is where the paths of ${label(owner)} meet. Remove that step instead, and this one goes with it.` };
  const join = n.type === 'parallel' ? node(spec, n.join) : undefined;
  const group = new Set([id, ...(join ? [join.id] : [])]);
  const after = join ? join.next : n.next ?? n.otherwise;
  const next = after && !group.has(after) ? after : undefined;
  const lines = [...group].flatMap((x) => linesTo(spec, x).map((l) => ({ ...l, to: x }))).filter((l) => !group.has(l.from));
  const needs = lines.filter((l) => l.to === id && l.slot !== 'onError' && l.slot !== 'compensate' && !l.slot.startsWith('path:'));
  if (!next && needs.length) {
    const who = [...new Set(needs.map((l) => (l.slot === 'start' ? 'the start' : label(node(spec, l.from)!))))];
    return { problem: `Nothing comes after this step, so ${who.join(' and ')} would lead nowhere. Point ${who.length > 1 ? 'them' : 'it'} at another step first.` };
  }
  let out = spec;
  for (const l of lines) {
    if (l.slot === 'onError' || l.slot === 'compensate') out = retarget(out, l.from, l.slot, undefined);
    else if (!l.slot.startsWith('path:')) out = retarget(out, l.from, l.slot, next);
  }
  out = {
    ...out,
    nodes: out.nodes.filter((x) => !group.has(x.id)).map((x) => {
      if (!x.paths?.some((p) => group.has(p))) return x;
      const gone = !next || next === x.join;
      return { ...x, paths: x.paths.flatMap((p) => (!group.has(p) ? [p] : gone ? [] : [next!])) };
    }),
  };
  // Only what this step alone kept in use: the steps on its paths, and its undo step.
  const had = reached(spec), has = reached(out);
  const mine = new Set([n.compensate, ...(join ? between(spec, n.paths || [], join.id) : [])]);
  const also = out.nodes.filter((x) => mine.has(x.id) && had.has(x.id) && !has.has(x.id)).map((x) => x.id);
  out = { ...out, nodes: out.nodes.filter((x) => !also.includes(x.id)) };
  return { spec: out, also: [...(join ? [join.id] : []), ...also] };
}

/** Where a step can lead, along any line. */
function ways(n: SpecNode): string[] {
  return [n.next, n.otherwise, n.onError, n.compensate, ...(n.branches || []).map((b) => b.next), ...(n.paths || [])].filter((x): x is string => !!x);
}

function reached(spec: Spec): Set<string> {
  return walk(spec, [spec.start]);
}

function between(spec: Spec, from: string[], stop: string): Set<string> {
  const seen = walk(spec, from, stop);
  seen.delete(stop);
  return seen;
}

function walk(spec: Spec, from: string[], stop?: string): Set<string> {
  const byId = new Map(spec.nodes.map((n) => [n.id, n]));
  const seen = new Set<string>();
  const queue = [...from];
  while (queue.length) {
    const id = queue.shift()!;
    if (seen.has(id) || !byId.has(id)) continue;
    seen.add(id);
    if (id !== stop) queue.push(...ways(byId.get(id)!));
  }
  return seen;
}

/** The steps that can run before this one, so whose results it can read. */
export function before(spec: Spec, id: string): SpecNode[] {
  return spec.nodes.filter((n) => n.id !== id && walk(spec, ways(n)).has(id));
}

/** Whether text a person wrote has the shape of a spec, so it can be drawn. What it means is for the server to check. */
export function isSpec(x: unknown): x is Spec {
  const o = x as Spec;
  const text = (v: unknown) => v === undefined || typeof v === 'string';
  return !!o && typeof o === 'object' && typeof o.start === 'string' && Array.isArray(o.nodes) && o.nodes.every((n) =>
    !!n && typeof n === 'object' && typeof n.id === 'string' && typeof n.type === 'string'
    && [n.name, n.next, n.otherwise, n.onError, n.compensate, n.join].every(text)
    && (n.branches === undefined || (Array.isArray(n.branches) && n.branches.every((b) => !!b && typeof b === 'object' && text(b.when) && text(b.next))))
    && (n.paths === undefined || (Array.isArray(n.paths) && n.paths.every((p) => typeof p === 'string'))));
}

export function label(n: SpecNode): string {
  return n.name || n.id;
}

/** Moves a decision's branch up or down: the first branch that is true wins, so order matters. */
export function moveBranch(spec: Spec, id: string, i: number, by: -1 | 1): Spec {
  const list = [...(node(spec, id)?.branches || [])];
  const j = i + by;
  if (j < 0 || j >= list.length) return spec;
  [list[i], list[j]] = [list[j], list[i]];
  return patch(spec, id, { branches: list });
}

// ------------------------------------------------------------------------------------------- conditions

export type Op = '=' | '!=' | '<' | '<=' | '>' | '>=';
/** One comparison. {@code value} is the right side as it is written in the spec: 50, true, 'damaged' or limits.maxAmount. */
export type Test = { field: string; op: Op; value: string };

const PATH = String.raw`[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*`;
const STRING = String.raw`'[^'\\]*'|"(?:[^"\\]|\\.)*"`;
const TEST = new RegExp(String.raw`^\s*(${PATH})\s*(<=|>=|!=|=|<|>)\s*(-?\d+(?:\.\d+)?|${STRING}|${PATH})\s*`);

/** The comparisons in "a = 1 and b <= 2", or null when the condition is anything else and must be edited as text. */
export function parseTests(when: string | undefined): Test[] | null {
  let rest = when || '';
  const out: Test[] = [];
  if (!rest.trim()) return [];
  for (;;) {
    const m = TEST.exec(rest);
    if (!m || ['and', 'or', 'in', 'true', 'false', 'null'].includes(m[1])) return null;
    out.push({ field: m[1], op: m[2] as Op, value: m[3] });
    rest = rest.slice(m[0].length);
    if (!rest) return out;
    const and = /^and\s+/.exec(rest);
    // "a = 1and" is not a comparison followed by "and".
    if (!and || !/\s$/.test(m[0])) return null;
    rest = rest.slice(and[0].length);
  }
}

export function writeTests(tests: Test[]): string {
  return tests.map((t) => `${t.field || ''} ${t.op} ${t.value || ''}`.trim()).join(' and ');
}

/** What a person types for a value, turned into how the spec writes it. */
export function writeValue(text: string): string {
  const t = text.trim();
  if (/^-?\d+(\.\d+)?$/.test(t) || ['true', 'false', 'null'].includes(t)) return t;
  if (/^(input|state|limits|args|participant|instance)\.[\w$.]*$/.test(t)) return t;
  if (/^'[^'\\]*'$/.test(t)) return t;
  return /['\\]/.test(t) ? JSON.stringify(t) : t === '' ? '' : `'${t}'`;
}

/** The value as a person reads it: without quotes, unless they say something a bare word would not. */
export function readValue(value: string): string {
  let text = value;
  if (/^'.*'$/s.test(value)) text = value.slice(1, -1);
  else if (/^".*"$/s.test(value)) try { text = JSON.parse(value); } catch { return value; }
  return text !== value && writeValue(text) !== value && value.startsWith("'") ? value : text;
}

// ------------------------------------------------------------------------------------------- inputs

export type Arg = { key: string; value: string };

/** The entries of "{'orderId': input.orderId, 'amount': 5}", or null when the expression is not a plain object. */
export function parseArgs(input: string | undefined): Arg[] | null {
  const s = (input || '').trim();
  if (!s) return [];
  if (!s.startsWith('{') || !s.endsWith('}')) return null;
  const parts: string[] = [];
  let depth = 0, quote = '', from = 1;
  for (let i = 1; i < s.length - 1; i++) {
    const c = s[i];
    if (quote) { if (c === '\\') i++; else if (c === quote) quote = ''; continue; }
    if (c === "'" || c === '"' || c === '`') quote = c;
    else if ('([{'.includes(c)) depth++;
    else if (')]}'.includes(c)) { if (--depth < 0) return null; }
    else if (c === ',' && !depth) { parts.push(s.slice(from, i)); from = i + 1; }
  }
  if (quote || depth) return null;
  const last = s.slice(from, -1);
  if (last.trim() || parts.length) parts.push(last);
  const out: Arg[] = [];
  for (const p of parts) {
    const m = /^\s*(?:'([^'\\]+)'|"([^"\\]+)")\s*:\s*([\s\S]+?)\s*$/.exec(p);
    if (!m) return null;
    out.push({ key: m[1] ?? m[2], value: m[3] });
  }
  return out;
}

export function writeArgs(args: Arg[]): string | undefined {
  const kept = args.filter((a) => a.key.trim() && a.value.trim());
  return kept.length ? `{${kept.map((a) => `${/['\\]/.test(a.key) ? JSON.stringify(a.key) : `'${a.key}'`}: ${a.value.trim()}`).join(', ')}}` : undefined;
}

// ------------------------------------------------------------------------------------------- durations

export type Unit = 'S' | 'M' | 'H' | 'D';

/** PT2M as 2 minutes; null when it mixes units and must be edited as text. */
export function parseDuration(iso: string): { n: number; unit: Unit } | null {
  const m = /^P(?:T(\d+)([SMH])|(\d+)D)$/.exec(iso);
  return m ? { n: Number(m[1] ?? m[3]), unit: (m[2] as Unit) ?? 'D' } : null;
}

export function writeDuration(n: number, unit: Unit): string {
  return unit === 'D' ? `P${n}D` : `PT${n}${unit}`;
}
