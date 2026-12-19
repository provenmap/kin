// The work map: who works with whom. Participants (triggers, workflow types, agent types, tools, systems, roles,
// people and robots) stand in columns, and an edge joins two of them when work passed between them in the chosen
// window. An edge's thickness is its volume; a pulse runs along it when work passes. Clicking an edge lists the
// instances that used it, and "Follow" numbers the edges one instance went along, in order.

import { $, el, sv, api, state, bus, time, trim, debounce, splitSession, reducedMotion } from './ui.js';
import { register, go } from './router.js';

// Columns, left to right, and the kinds that stand in each.
const COLUMNS = [['trigger', 'app'], ['workflow'], ['agent'], ['tool', 'system'], ['role', 'person', 'robot']];
const KIND_LABEL = { trigger: 'trigger', app: 'application', workflow: 'workflow', agent: 'agent', tool: 'tool',
  system: 'system', role: 'role inbox', person: 'person', robot: 'robot' };
const W = 168, H = 44, GX = 80, GY = 14, TOP = 30, LEFT = 16;

let windowName = '5m';
let flows = null;
let picked = null;     // the edge key whose instances are listed
let journey = null;    // {instanceId, flows}
let pos = new Map();   // participant id -> {x, y}
let edgeEls = new Map(); // "from\u0000to" -> path element
let timer = null;
const pulses = [];
let raf = 0;

register('map', {
  show(args) {
    if (args[0] && (!journey || journey.instanceId !== args[0])) follow(args[0]);
    if (!args[0] && journey) { journey = null; renderSide(); }
    load();
    clearInterval(timer);
    timer = setInterval(() => { if (!state.paused) load(); }, 5000);
  },
  hide() { clearInterval(timer); timer = null; },
});

for (const b of document.querySelectorAll('#map-window button')) {
  b.addEventListener('click', () => {
    windowName = b.dataset.w;
    for (const x of document.querySelectorAll('#map-window button')) x.setAttribute('aria-pressed', String(x === b));
    load();
  });
}

const reload = debounce(() => load(), 800);

bus.on('activity', (a) => {
  if (state.view !== 'map') return;
  const d = a.data || {};
  if (!d.from || !d.to) return;
  const path = edgeEls.get(`${d.from}\u0000${d.to}`);
  if (path) pulse(path);
  else reload(); // A participant or an edge the map has not drawn yet.
  if (journey && belongs(a, journey.instanceId)) {
    journey.flows.push({ from: d.from, to: d.to, kind: a.kind, at: a.at, entityType: a.entityType, entityId: a.entityId });
    draw();
    renderSide();
  }
});

function belongs(a, id) {
  const e = a.entityId;
  return e === id || e.includes(`|${id}/`) || e.endsWith(`|${id}`) || e.startsWith(`workflow:${id}:`);
}

async function load() {
  try { flows = await api(`api/flows?window=${windowName}`); } catch (e) { console.warn(e); return; }
  if (state.view !== 'map') return;
  draw();
  renderSide();
}

async function follow(instanceId) {
  try { journey = await api(`api/flows?instance=${encodeURIComponent(instanceId)}`); } catch (e) { console.warn(e); return; }
  draw();
  renderSide();
}

const keyOf = (e) => `${e.from}\u0000${e.to}`;

function draw() {
  if (!flows) return;
  const svg = $('#map-svg');
  const nodes = new Map(flows.nodes.map((n) => [n.id, n]));
  // A followed instance may have used edges older than the window: draw their participants too.
  for (const f of (journey && journey.flows) || []) {
    for (const id of [f.from, f.to]) if (!nodes.has(id)) {
      const i = id.indexOf(':');
      nodes.set(id, { id, kind: i > 0 ? id.slice(0, i) : 'other', label: i > 0 ? id.slice(i + 1) : id, count: 0 });
    }
  }
  const columns = COLUMNS.map((kinds) => [...nodes.values()].filter((n) => kinds.includes(n.kind))
    .sort((a, b) => kinds.indexOf(a.kind) - kinds.indexOf(b.kind) || a.label.localeCompare(b.label)));
  const other = [...nodes.values()].filter((n) => !COLUMNS.flat().includes(n.kind));
  if (other.length) columns.push(other);
  pos = new Map();
  columns.forEach((col, c) => col.forEach((n, r) => pos.set(n.id, { x: LEFT + c * (W + GX), y: TOP + r * (H + GY), n })));
  const width = LEFT * 2 + columns.length * (W + GX) - GX + 60;
  const height = TOP + Math.max(1, ...columns.map((c) => c.length)) * (H + GY) + 10;
  svg.setAttribute('viewBox', `0 0 ${width} ${height}`);
  // The map scales to the width it has, so every column stays in view.
  svg.removeAttribute('width');
  svg.removeAttribute('height');
  svg.style.maxWidth = `${width}px`;
  svg.replaceChildren();
  if (!nodes.size) {
    const t = sv('text', { x: 16, y: 40, class: 'p-turn' });
    t.textContent = 'No work has moved in this window yet.';
    svg.append(t);
    return;
  }
  const defs = sv('defs');
  for (const [id, cls] of [['m-arrow', 'm-arrow'], ['m-arrow-on', 'm-arrow on']]) {
    const m = sv('marker', { id, viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 9, markerHeight: 9, orient: 'auto-start-reverse',
      markerUnits: 'userSpaceOnUse' });
    m.append(sv('path', { d: 'M0,0 L10,5 L0,10 z', class: cls }));
    defs.append(m);
  }
  svg.append(defs);
  COLUMNS.forEach((kinds, c) => {
    const t = sv('text', { x: LEFT + c * (W + GX), y: 16, class: 'm-col' });
    t.textContent = kinds.map((k) => KIND_LABEL[k] + 's').join(' · ');
    svg.append(t);
  });

  // Journey order: the first time the instance used each edge.
  const order = new Map();
  for (const f of (journey && journey.flows) || []) if (!order.has(keyOf(f))) order.set(keyOf(f), order.size + 1);
  const edges = [...flows.edges];
  for (const f of (journey && journey.flows) || []) {
    if (!edges.some((e) => keyOf(e) === keyOf(f))) edges.push({ from: f.from, to: f.to, count: 0, kinds: {}, recent: [] });
  }
  const max = Math.max(1, ...edges.map((e) => e.count));
  const edgeLayer = sv('g'), labelLayer = sv('g'), nodeLayer = sv('g');
  edgeEls = new Map();
  for (const e of edges) {
    const a = pos.get(e.from), b = pos.get(e.to);
    if (!a || !b) continue;
    let d;
    if (a.x === b.x) {
      // Same column (an agent calling an agent): an arc out to the right.
      const x = a.x + W, bulge = 40 + Math.abs(b.y - a.y) * 0.15;
      d = `M${x},${a.y + H / 2} C${x + bulge},${a.y + H / 2} ${x + bulge},${b.y + H / 2} ${x + 2},${b.y + H / 2}`;
    } else if (a.x < b.x) {
      const x1 = a.x + W, x2 = b.x, mx = (x1 + x2) / 2;
      d = `M${x1},${a.y + H / 2} C${mx},${a.y + H / 2} ${mx},${b.y + H / 2} ${x2},${b.y + H / 2}`;
    } else {
      const x1 = a.x, x2 = b.x + W, mx = (x1 + x2) / 2;
      d = `M${x1},${a.y + H / 2} C${mx},${a.y + H / 2 + 30} ${mx},${b.y + H / 2 + 30} ${x2},${b.y + H / 2}`;
    }
    const key = keyOf(e);
    const n = order.get(key);
    const on = n != null || key === picked;
    const dim = journey && n == null;
    const path = sv('path', { d, class: `m-edge${on ? ' on' : ''}${dim ? ' dim' : ''}`,
      'stroke-width': (1.2 + 6 * Math.sqrt(e.count / max)).toFixed(1), 'marker-end': `url(#${on ? 'm-arrow-on' : 'm-arrow'})` });
    const title = sv('title');
    title.textContent = `${e.from} → ${e.to}: ${e.count} in ${windowName}` + Object.entries(e.kinds || {}).map(([k, v]) => `\n${k} ${v}`).join('');
    path.append(title);
    path.addEventListener('click', () => { picked = key; draw(); renderSide(); });
    edgeLayer.append(path);
    edgeEls.set(key, path);
    if (n != null) {
      try {
        const p = path.getPointAtLength(path.getTotalLength() * 0.5);
        labelLayer.append(sv('circle', { cx: p.x, cy: p.y, r: 9, class: 'm-step' }));
        const t = sv('text', { x: p.x, y: p.y + 3.5, class: 'm-step-n', 'text-anchor': 'middle' });
        t.textContent = n;
        labelLayer.append(t);
      } catch (err) { /* not laid out yet */ }
    }
  }
  for (const { x, y, n } of pos.values()) {
    const used = !journey || (journey.flows || []).some((f) => f.from === n.id || f.to === n.id);
    const g = sv('g', { class: `m-node k-${n.kind}${used ? '' : ' dim'}`, transform: `translate(${x},${y})` });
    g.append(sv('rect', { width: W, height: H, rx: 8 }));
    const k = sv('text', { x: 10, y: 15, class: 'kind' });
    k.textContent = KIND_LABEL[n.kind] || n.kind;
    const l = sv('text', { x: 10, y: 33 });
    l.textContent = trim(n.label, 24);
    const c = sv('text', { x: W - 8, y: 15, class: 'n', 'text-anchor': 'end' });
    c.textContent = n.count ? String(n.count) : '';
    const title = sv('title');
    title.textContent = `${n.id}: ${n.count} moves in ${windowName}`;
    g.append(k, l, c, title);
    nodeLayer.append(g);
  }
  svg.append(edgeLayer, nodeLayer, labelLayer);
}

/** A dot that runs along an edge when work passes along it. */
function pulse(path) {
  if (pulses.length > 80 || reducedMotion()) return;
  let len;
  try { len = path.getTotalLength(); } catch (e) { return; }
  const dot = sv('circle', { r: 4, class: 'm-pulse' });
  path.parentNode.append(dot);
  pulses.push({ dot, path, len, start: performance.now() });
  if (!raf) raf = requestAnimationFrame(step);
}

function step(now) {
  raf = 0;
  for (let i = pulses.length - 1; i >= 0; i--) {
    const p = pulses[i];
    const t = (now - p.start) / 900;
    if (t >= 1 || !p.path.isConnected) { p.dot.remove(); pulses.splice(i, 1); continue; }
    const pt = p.path.getPointAtLength(p.len * t);
    p.dot.setAttribute('cx', pt.x);
    p.dot.setAttribute('cy', pt.y);
  }
  if (pulses.length) raf = requestAnimationFrame(step);
}

// ------------------------------------------------------------------------------------------- side panel

function openEntity(r) {
  if (r.entityType === 'workflow') go('workflows', r.entityId);
  else if (r.entityType === 'session') go('sessions', r.entityId);
  else go('participants');
}

/** The instance a notice belongs to, if it can be told from its ids. */
function instanceOf(r) {
  if (r.entityType === 'workflow') return r.entityId;
  if (r.entityType === 'session') {
    const sid = splitSession(r.entityId)[1];
    return sid.includes('/') ? sid.slice(0, sid.indexOf('/')) : null;
  }
  const m = /^workflow:([^:]+):/.exec(r.entityId);
  return m ? decodeURIComponent(m[1]) : null;
}

function renderSide() {
  const side = $('#map-side');
  const parts = [];
  if (journey) {
    parts.push(el('div', { class: 'detail-head sub' },
      el('h3', { text: 'Journey' }),
      el('button', { class: 'link', type: 'button', text: 'stop following', onclick: () => go('map') })));
    parts.push(el('p', { class: 'hint' }, 'Instance ',
      el('button', { class: 'link mono', type: 'button', text: journey.instanceId, onclick: () => go('workflows', journey.instanceId) }),
      `: ${journey.flows.length} moves, numbered on the map in the order they first happened.`));
    parts.push(el('ol', { class: 'journey' }, ...journey.flows.map((f) => el('li', {},
      el('span', { class: 'mono dim', text: time(f.at) + ' ' }),
      el('span', { text: `${f.from} → ${f.to}` }),
      el('span', { class: 'dim', text: ` (${f.kind})` })))));
  }
  const e = picked && flows && flows.edges.find((x) => keyOf(x) === picked);
  if (e) {
    parts.push(el('div', { class: 'detail-head sub' }, el('h3', { text: 'Edge' }),
      el('button', { class: 'link', type: 'button', text: 'close', onclick: () => { picked = null; draw(); renderSide(); } })));
    parts.push(el('p', {}, el('b', { text: `${e.from} → ${e.to}` })));
    parts.push(el('p', { class: 'hint', text: `${e.count} in the last ${windowName}: ` +
      Object.entries(e.kinds).map(([k, v]) => `${k} ${v}`).join(', ') }));
    parts.push(el('div', { class: 'hint', text: 'Latest instances:' }));
    parts.push(el('ul', { class: 'edge-recent' }, ...e.recent.map((r) => {
      const inst = instanceOf(r);
      return el('li', {},
        el('button', { class: 'link mono', type: 'button', text: trim(r.entityType === 'session' ? splitSession(r.entityId)[1] : r.entityId, 40),
          title: `Open ${r.entityType} ${r.entityId}`, onclick: () => openEntity(r) }),
        el('span', { class: 'dim', text: ` ${time(r.at)}` }),
        inst ? el('button', { class: 'link', type: 'button', text: 'follow', title: `Number the edges ${inst} went along`,
          onclick: () => go('map', inst) }) : null);
    })));
  }
  if (!parts.length) {
    parts.push(el('p', { class: 'hint', text: 'Click an edge to see the instances that used it, then "follow" one to number its journey across the map. A pulse runs along an edge each time work passes along it.' }));
  }
  side.replaceChildren(...parts);
}
