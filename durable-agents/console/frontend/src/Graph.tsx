// A workflow graph drawn from its spec: steps left to right by distance from the start. Each node can carry a
// state (from an instance), a diff mark (against another version) and validation errors. State is a mark and a
// word, never colour alone.

import type { JSX } from 'preact';
import type { Slot, Spec, SpecNode } from './specEdit';

export type { Spec, SpecNode };
export type NodeMark = { state?: 'done' | 'active' | 'failed' | 'skipped' | 'cancelled'; diff?: 'added' | 'changed'; errors?: string[] };

type Edge = { from: string; to: string; label?: string; kind: 'next' | 'error' | 'undo'; slot: Slot };

export function edgesOf(spec: Spec): Edge[] {
  const out: Edge[] = [];
  for (const n of spec.nodes) {
    if (n.next) out.push({ from: n.id, to: n.next, kind: 'next', slot: 'next' });
    (n.branches || []).forEach((b, i) => out.push({ from: n.id, to: b.next, label: shorten(b.when || ''), kind: 'next', slot: `branch:${i}` }));
    if (n.otherwise) out.push({ from: n.id, to: n.otherwise, label: 'otherwise', kind: 'next', slot: 'otherwise' });
    (n.paths || []).forEach((p, i) => out.push({ from: n.id, to: p, kind: 'next', slot: `path:${i}` }));
    if (n.onError) out.push({ from: n.id, to: n.onError, label: 'on error', kind: 'error', slot: 'onError' });
    if (n.compensate) out.push({ from: n.id, to: n.compensate, label: 'undo', kind: 'undo', slot: 'compensate' });
  }
  return out;
}

function shorten(s: string) {
  return s.length > 28 ? s.slice(0, 27) + '…' : s;
}

const W = 168, H = 50, GY = 22;

const MARK: Record<string, [string, string]> = {
  done: ['✓', 'done'], active: ['▶', 'running'], failed: ['✕', 'failed'], skipped: ['↷', 'skipped'], cancelled: ['⊘', 'cancelled'],
};

/**
 * With {@code onInsert}, every ordinary line carries a + that asks for a step there. A decision's lines are then numbered
 * like the conditions in its form, which leaves room for the + where several lines leave one step.
 */
export function Graph({ spec, marks = {}, selected, onSelect, onInsert, inserting, label }: {
  spec: Spec; marks?: Record<string, NodeMark>; selected?: string | null; onSelect?: (id: string) => void;
  onInsert?: (from: string, slot: Slot) => void; inserting?: { from: string; slot: Slot } | null; label: string;
}) {
  const GX = onInsert ? 112 : 64, PAD = 16, LEFT = onInsert ? 62 : PAD;
  const ids = new Set(spec.nodes.map((n) => n.id));
  const edges = edgesOf(spec).filter((e) => ids.has(e.from));
  // Layers: shortest distance from the start along ordinary edges; nodes only reached by error or undo edges, or
  // not at all, go after the rest.
  const layer: Record<string, number> = {};
  const queue = ids.has(spec.start) ? [spec.start] : [];
  if (queue.length) layer[spec.start] = 0;
  while (queue.length) {
    const id = queue.shift()!;
    for (const e of edges) if (e.from === id && e.kind === 'next' && ids.has(e.to) && layer[e.to] == null) { layer[e.to] = layer[id] + 1; queue.push(e.to); }
  }
  let max = Math.max(0, ...Object.values(layer));
  for (const n of spec.nodes) if (layer[n.id] == null) {
    const from = edges.find((e) => e.to === n.id && layer[e.from] != null);
    layer[n.id] = from ? layer[from.from] + 1 : max + 1;
  }
  max = Math.max(0, ...Object.values(layer));
  const cols: string[][] = Array.from({ length: max + 1 }, () => []);
  for (const n of spec.nodes) cols[layer[n.id]].push(n.id);
  const rows = Math.max(1, ...cols.map((c) => c.length));
  const pos: Record<string, { x: number; y: number }> = {};
  cols.forEach((c, x) => c.forEach((id, i) => {
    const offset = ((rows - c.length) * (H + GY)) / 2;
    pos[id] = { x: LEFT + x * (W + GX), y: PAD + offset + i * (H + GY) };
  }));
  const width = LEFT + PAD + (max + 1) * W + max * GX;
  const height = PAD * 2 + rows * H + (rows - 1) * GY;
  const byId = new Map(spec.nodes.map((n) => [n.id, n]));
  const nth: Record<string, number> = {};
  const plus = (from: string, slot: Slot, x: number, y: number) => {
    const on = inserting?.from === from && inserting.slot === slot;
    // The step's form has the same choice as a button, so the keyboard does not have to stop at every line.
    return <g key={`${from} ${slot}`} class={`plus ${on ? 'on' : ''}`} transform={`translate(${x},${y})`} onClick={() => onInsert!(from, slot)} aria-hidden="true">
      <title>Add a step here</title><circle r="12" class="hit" /><circle r="8.5" /><path d="M-4,0 H4 M0,-4 V4" />
    </g>;
  };
  // Drawn last, so that no line or box covers one.
  const pluses: JSX.Element[] = [];
  const bulge = onInsert ? 160 : 40;
  const first = pos[spec.start];
  return <div class="graph-wrap">
    <svg class="graph" viewBox={`0 0 ${width} ${height}`} width={width} height={height} role="group" aria-label={label}>
      <defs>
        <marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
          <path d="M0,0 L10,5 L0,10 z" class="arrow" />
        </marker>
      </defs>
      {onInsert && first && <g class="edge next">
        <path d={`M${first.x - 46},${first.y + H / 2} H${first.x}`} marker-end="url(#arrow)" />
      </g>}
      {edges.filter((e) => pos[e.to]).map((e, i) => {
        const a = pos[e.from], b = pos[e.to];
        const back = b.x <= a.x;
        const x1 = a.x + W, y1 = a.y + H / 2, x2 = back ? b.x + W / 2 : b.x, y2 = back ? b.y + (b.y > a.y ? 0 : H) : b.y + H / 2;
        const mx = (x1 + x2) / 2;
        const d = back ? `M${x1},${y1} C${x1 + bulge},${y1} ${x2},${y2 + (b.y > a.y ? -40 : 40)} ${x2},${y2}`
          : `M${x1},${y1} C${mx},${y1} ${mx},${y2} ${x2},${y2}`;
        const branch = e.slot.startsWith('branch:') ? Number(e.slot.slice(7)) + 1 : 0;
        const text = onInsert && branch ? `if ${branch}` : e.label;
        const k = onInsert && e.kind !== 'undo' ? (nth[e.from] = (nth[e.from] ?? -1) + 1) : 0;
        const at = pointAt(back ? [[x1, y1], [x1 + bulge, y1], [x2, y2 + (b.y > a.y ? -40 : 40)], [x2, y2]] : [[x1, y1], [mx, y1], [mx, y2], [x2, y2]], 20 + 19 * (k % 4));
        if (onInsert && e.kind !== 'undo') pluses.push(plus(e.from, e.slot, at[0], at[1]));
        return <g key={i} class={`edge ${e.kind}`}>
          <path d={d} marker-end="url(#arrow)">{branch > 0 && <title>{byId.get(e.from)?.branches?.[branch - 1]?.when}</title>}</path>
          {text && (back
            ? <text x={mx} y={(y1 + y2) / 2 - 4} text-anchor="middle">{text}</text>
            : <text x={x2 - 6} y={y2 - 6} text-anchor="end">{text}</text>)}
        </g>;
      })}
      {spec.nodes.map((n) => {
        const p = pos[n.id];
        const m = marks[n.id] || {};
        const state = m.state ? MARK[m.state] : null;
        const cls = ['node', m.state || '', m.diff || '', m.errors?.length ? 'invalid' : '', selected === n.id ? 'sel' : ''].join(' ');
        const words = [n.type, state?.[1], m.diff === 'added' ? 'new in this version' : m.diff === 'changed' ? 'changed' : '',
          m.errors?.length ? `${m.errors.length} problem${m.errors.length > 1 ? 's' : ''}` : ''].filter(Boolean).join(', ');
        return <g key={n.id} id={onInsert ? `step-${n.id}` : undefined} class={cls} transform={`translate(${p.x},${p.y})`} tabIndex={onSelect ? 0 : undefined}
          role={onSelect ? 'button' : undefined} aria-label={`${n.name || n.id}: ${words}`}
          onClick={() => onSelect?.(n.id)} onKeyDown={(e) => { if ((e.key === 'Enter' || e.key === ' ') && onSelect) { e.preventDefault(); onSelect(n.id); } }}>
          <title>{[n.name || n.id, words, ...(m.errors || [])].join('\n')}</title>
          <rect width={W} height={H} rx="7" />
          <text x="10" y="20" class="n-name">{clip(n.name || n.id, 22)}</text>
          <text x="10" y="38" class="n-type">{n.type}{byId.get(n.id)?.name ? ` · ${clip(n.id, 14)}` : ''}</text>
          {state && <text x={W - 10} y="20" text-anchor="end" class="n-mark">{state[0]}</text>}
          {m.diff && !m.errors?.length && <text x={W - 10} y="38" text-anchor="end" class="n-diff">{m.diff === 'added' ? 'new' : 'changed'}</text>}
          {m.errors?.length ? <text x={W - 10} y="38" text-anchor="end" class="n-err">! {m.errors.length}</text> : null}
        </g>;
      })}
      {onInsert && first && plus('', 'start', first.x - 32, first.y + H / 2)}
      {pluses}
    </svg>
  </div>;
}

/** The point on a curve this far from its start, so the + of each line leaving one step gets its own distance. */
function pointAt(c: number[][], far: number): [number, number] {
  const at = (t: number, i: 0 | 1) => (1 - t) ** 3 * c[0][i] + 3 * (1 - t) ** 2 * t * c[1][i] + 3 * (1 - t) * t * t * c[2][i] + t ** 3 * c[3][i];
  for (let t = 0.02; t < 0.9; t += 0.01) {
    if (Math.hypot(at(t, 0) - c[0][0], at(t, 1) - c[0][1]) >= far) return [at(t, 0), at(t, 1)];
  }
  return [at(0.5, 0), at(0.5, 1)];
}

function clip(s: string, n: number) {
  return s.length > n ? s.slice(0, n - 1) + '…' : s;
}

/** Nodes added or changed between two specs, and the ids of nodes removed. */
export function specDiff(before: Spec | null, after: Spec): { marks: Record<string, NodeMark>; removed: string[]; changes: string[] } {
  const marks: Record<string, NodeMark> = {};
  const changes: string[] = [];
  if (!before) return { marks, removed: [], changes };
  const old = new Map(before.nodes.map((n) => [n.id, n]));
  for (const n of after.nodes) {
    const o = old.get(n.id);
    if (!o) { marks[n.id] = { diff: 'added' }; changes.push(`${n.id}: new ${n.type} step`); continue; }
    const keys = Array.from(new Set([...Object.keys(o), ...Object.keys(n)])).filter((k) => k !== 'ui');
    const changed = keys.filter((k) => JSON.stringify(o[k]) !== JSON.stringify(n[k]));
    if (!changed.length) continue;
    marks[n.id] = { diff: 'changed' };
    const conditions = changed.includes('branches') ? conditionChanges(o, n) : [];
    const others = changed.filter((k) => k !== 'branches' || !conditions.length);
    if (others.length) changes.push(`${n.id}: ${others.join(', ')} changed`);
    for (const c of conditions) changes.push(`${n.id}: ${c}`);
  }
  const removed = before.nodes.filter((n) => !after.nodes.some((x) => x.id === n.id)).map((n) => n.id);
  for (const r of removed) changes.push(`${r}: removed`);
  for (const k of Array.from(new Set([...Object.keys(before), ...Object.keys(after)]))) {
    if (['nodes', 'start', 'version', 'ui'].includes(k)) continue;
    if (JSON.stringify(before[k]) !== JSON.stringify(after[k])) changes.push(`the workflow's ${k} changed`);
  }
  if (before.start !== after.start) changes.push(`starts at ${after.start} instead of ${before.start}`);
  return { marks, removed, changes };
}

/** What changed in a decision, when it still has the same number of conditions; otherwise nothing, and the caller says "branches". */
function conditionChanges(o: SpecNode, n: SpecNode): string[] {
  const a = o.branches || [], b = n.branches || [];
  if (a.length !== b.length) return [];
  return b.flatMap((x, i) => [
    ...(x.when !== a[i].when ? [`condition ${i + 1} was “${a[i].when}” and is now “${x.when}”`] : []),
    ...(x.next !== a[i].next ? [`condition ${i + 1} goes to ${x.next} instead of ${a[i].next}`] : [])]);
}

/** Validation errors are written "nodeId: problem"; this files each under its node. */
export function errorsByNode(errors: string[], spec: Spec | null): { marks: Record<string, NodeMark>; general: string[] } {
  const marks: Record<string, NodeMark> = {};
  const general: string[] = [];
  const ids = new Set(spec?.nodes.map((n) => n.id) || []);
  for (const e of errors) {
    const id = e.split(':')[0];
    if (ids.has(id)) (marks[id] ||= { errors: [] }).errors!.push(e.slice(id.length + 1).trim());
    else general.push(e);
  }
  return { marks, general };
}
