// A workflow graph drawn from its spec: steps left to right by distance from the start. Each node can carry a
// state (from an instance), a diff mark (against another version) and validation errors. State is a mark and a
// word, never colour alone.

export type SpecNode = {
  id: string; type: string; name?: string; next?: string; onError?: string; compensate?: string; otherwise?: string;
  branches?: { when: string; next: string }[]; paths?: string[]; join?: string;
  [k: string]: unknown;
};
export type Spec = { id: string; name?: string; start: string; nodes: SpecNode[] };
export type NodeMark = { state?: 'done' | 'active' | 'failed' | 'skipped' | 'cancelled'; diff?: 'added' | 'changed'; errors?: string[] };

type Edge = { from: string; to: string; label?: string; kind: 'next' | 'error' | 'undo' };

export function edgesOf(spec: Spec): Edge[] {
  const out: Edge[] = [];
  for (const n of spec.nodes) {
    if (n.next) out.push({ from: n.id, to: n.next, kind: 'next' });
    for (const b of n.branches || []) out.push({ from: n.id, to: b.next, label: shorten(b.when), kind: 'next' });
    if (n.otherwise) out.push({ from: n.id, to: n.otherwise, label: 'otherwise', kind: 'next' });
    for (const p of n.paths || []) out.push({ from: n.id, to: p, kind: 'next' });
    if (n.onError) out.push({ from: n.id, to: n.onError, label: 'on error', kind: 'error' });
    if (n.compensate) out.push({ from: n.id, to: n.compensate, label: 'undo', kind: 'undo' });
  }
  return out;
}

function shorten(s: string) {
  return s.length > 28 ? s.slice(0, 27) + '…' : s;
}

const W = 168, H = 50, GX = 64, GY = 22, PAD = 16;

const MARK: Record<string, [string, string]> = {
  done: ['✓', 'done'], active: ['▶', 'running'], failed: ['✕', 'failed'], skipped: ['↷', 'skipped'], cancelled: ['⊘', 'cancelled'],
};

export function Graph({ spec, marks = {}, selected, onSelect, label }: {
  spec: Spec; marks?: Record<string, NodeMark>; selected?: string | null; onSelect?: (id: string) => void; label: string;
}) {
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
    pos[id] = { x: PAD + x * (W + GX), y: PAD + offset + i * (H + GY) };
  }));
  const width = PAD * 2 + (max + 1) * W + max * GX;
  const height = PAD * 2 + rows * H + (rows - 1) * GY;
  const byId = new Map(spec.nodes.map((n) => [n.id, n]));
  return <div class="graph-wrap">
    <svg class="graph" viewBox={`0 0 ${width} ${height}`} width={width} height={height} role="group" aria-label={label}>
      <defs>
        <marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
          <path d="M0,0 L10,5 L0,10 z" class="arrow" />
        </marker>
      </defs>
      {edges.filter((e) => pos[e.to]).map((e, i) => {
        const a = pos[e.from], b = pos[e.to];
        const back = b.x <= a.x;
        const x1 = a.x + W, y1 = a.y + H / 2, x2 = back ? b.x + W / 2 : b.x, y2 = back ? b.y + (b.y > a.y ? 0 : H) : b.y + H / 2;
        const mx = (x1 + x2) / 2;
        const d = back ? `M${x1},${y1} C${x1 + 40},${y1} ${x2},${y2 + (b.y > a.y ? -40 : 40)} ${x2},${y2}`
          : `M${x1},${y1} C${mx},${y1} ${mx},${y2} ${x2},${y2}`;
        return <g key={i} class={`edge ${e.kind}`}>
          <path d={d} marker-end="url(#arrow)" />
          {e.label && (back
            ? <text x={mx} y={(y1 + y2) / 2 - 4} text-anchor="middle">{e.label}</text>
            : <text x={x2 - 6} y={y2 - 6} text-anchor="end">{e.label}</text>)}
        </g>;
      })}
      {spec.nodes.map((n) => {
        const p = pos[n.id];
        const m = marks[n.id] || {};
        const state = m.state ? MARK[m.state] : null;
        const cls = ['node', m.state || '', m.diff || '', m.errors?.length ? 'invalid' : '', selected === n.id ? 'sel' : ''].join(' ');
        const words = [n.type, state?.[1], m.diff === 'added' ? 'new in this version' : m.diff === 'changed' ? 'changed' : '',
          m.errors?.length ? `${m.errors.length} problem${m.errors.length > 1 ? 's' : ''}` : ''].filter(Boolean).join(', ');
        return <g key={n.id} class={cls} transform={`translate(${p.x},${p.y})`} tabIndex={onSelect ? 0 : undefined}
          role={onSelect ? 'button' : undefined} aria-label={`${n.name || n.id}: ${words}`}
          onClick={() => onSelect?.(n.id)} onKeyDown={(e) => { if ((e.key === 'Enter' || e.key === ' ') && onSelect) { e.preventDefault(); onSelect(n.id); } }}>
          <title>{[n.name || n.id, words, ...(m.errors || [])].join('\n')}</title>
          <rect width={W} height={H} rx="7" />
          <text x="10" y="20" class="n-name">{clip(n.name || n.id, 22)}</text>
          <text x="10" y="38" class="n-type">{n.type}{byId.get(n.id)?.name ? ` · ${clip(n.id, 14)}` : ''}</text>
          {state && <text x={W - 10} y="20" text-anchor="end" class="n-mark">{state[0]}</text>}
          {m.diff && <text x={W - 10} y="38" text-anchor="end" class="n-diff">{m.diff === 'added' ? 'new' : 'changed'}</text>}
          {m.errors?.length ? <text x={W - 10} y="38" text-anchor="end" class="n-err">! {m.errors.length}</text> : null}
        </g>;
      })}
    </svg>
  </div>;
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
    if (changed.length) { marks[n.id] = { diff: 'changed' }; changes.push(`${n.id}: ${changed.join(', ')} changed`); }
  }
  const removed = before.nodes.filter((n) => !after.nodes.some((x) => x.id === n.id)).map((n) => n.id);
  for (const r of removed) changes.push(`${r}: removed`);
  if (before.start !== after.start) changes.push(`starts at ${after.start} instead of ${before.start}`);
  return { marks, removed, changes };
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
