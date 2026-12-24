// The work map: who works with whom. Everything registered (triggers, workflow types, agent types, tools, systems,
// roles, people and robots) stands in columns from the start, with a faint edge wherever one may hand work to
// another. An edge that carried work in the chosen window is solid, and its thickness is its volume; a pulse runs
// along it when work passes. Clicking a participant says what it is and who it works with. Clicking an edge lists
// the instances that used it, and "Follow" numbers the edges one instance went along, in order.
//
// In demo mode the application can offer work to start by hand. The map then plays that one request move by move.

import { $, el, sv, api, state, bus, time, trim, debounce, splitSession, reducedMotion } from './ui.js';
import { register, go } from './router.js';
import { Run } from './run.js';
import { AGENT_COLOURS, learnLooks, look, tile, inlineTile } from './icons.js';

// Columns, left to right, and the kinds that stand in each.
const COLUMNS = [['trigger', 'app'], ['workflow'], ['agent'], ['tool', 'system'], ['role', 'person', 'robot']];
const KIND_LABEL = { trigger: 'trigger', app: 'application', workflow: 'workflow', agent: 'agent', tool: 'tool',
  system: 'system', role: 'role inbox', person: 'person', robot: 'robot' };
const COLUMN_LABEL = { app: 'application', trigger: 'triggers', workflow: 'workflows', agent: 'agents', tool: 'tools',
  system: 'outside systems', role: 'inboxes', person: 'people', robot: 'robots' };
const W = 194, H = 42, GX = 76, GY = 11, TOP = 30, LEFT = 16;
const PLAY_MS = 1100;  // time between two moves of a request being played

let windowName = '5m';
let flows = null;
let picked = null;     // the edge key whose instances are listed
let journey = null;    // {instanceId, flows}
let pos = new Map();   // participant id -> {x, y}
let edgeEls = new Map(); // "from\u0000to" -> path element
let timer = null;
const pulses = [];
let raf = 0;
let topology = { nodes: [], edges: [], steps: {} };
let selected = null;   // the participant whose links are lit
let run = null;        // the request started by hand that the map is playing
let byHand = false;    // move on only when Next is pressed
let player = null;
let tasks = [];        // open tasks for people, while a request waits for one
let recent = [];       // notices that may belong to a request whose start has not been answered yet
let startsLoaded = false;
let storyLength = 0;   // steps listed when the side panel was last drawn

register('map', {
  show(args) {
    if (args[0] && (!journey || journey.instanceId !== args[0])) follow(args[0]);
    if (!args[0] && journey) { journey = null; renderSide(); }
    loadTopology();
    startPanel();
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
  recent.push(a);
  if (recent.length > 400) recent = recent.slice(-300);
  if (run && run.add(a)) { renderSide(); play(); }
  if (state.view !== 'map') return;
  const d = a.data || {};
  if (!d.from || !d.to) return;
  const path = edgeEls.get(`${d.from}\u0000${d.to}`);
  // While a request is being played, its own pulses come from the player, at a readable pace.
  if (path) { if (!run || !run.owns(a)) pulse(path); }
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

async function loadTopology() {
  try { topology = await api('api/topology'); } catch (e) { console.warn(e); return; }
  learnLooks(topology.nodes);
  if (run) run.steps = topology.steps;
  draw();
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
  const svg = $('#map-svg');
  const nodes = new Map(topology.nodes.map((n) => [n.id, { ...n, count: 0 }]));
  for (const n of (flows && flows.nodes) || []) {
    // The steps of a plan run as a workflow of their own; the map shows them as the workflow that asked for the plan.
    if (n.kind === 'workflow' && n.label.includes('--')) continue;
    nodes.set(n.id, { ...n, ...nodes.get(n.id), count: n.count });
  }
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
  const tallest = Math.max(1, ...columns.map((c) => c.length));
  untangle(columns, tallest);
  pos = new Map();
  columns.forEach((col, c) => {
    const offset = ((tallest - col.length) * (H + GY)) / 2;
    col.forEach((n, r) => pos.set(n.id, { x: LEFT + c * (W + GX), y: TOP + offset + r * (H + GY), n }));
  });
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
  // One arrowhead per colour an edge can have: an edge that an agent hands work along wears the agent's colour.
  const tints = [...Array(AGENT_COLOURS).keys()].map((i) => `tint-${i + 1}`).concat('tint-other');
  for (const [id, cls] of [['m-arrow', 'm-arrow'], ['m-arrow-on', 'm-arrow on'], ...tints.map((t) => [`m-arrow-${t}`, `m-arrow on ${t}`])]) {
    const m = sv('marker', { id, viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 9, markerHeight: 9, orient: 'auto-start-reverse',
      markerUnits: 'userSpaceOnUse' });
    m.append(sv('path', { d: 'M0,0 L10,5 L0,10 z', class: cls }));
    defs.append(m);
  }
  svg.append(defs);
  COLUMNS.forEach((kinds, c) => {
    const t = sv('text', { x: LEFT + c * (W + GX), y: 16, class: 'm-col' });
    t.textContent = kinds.map((k) => COLUMN_LABEL[k]).join(' · ');
    svg.append(t);
  });

  // Journey order: the first time the instance used each edge. A request being played uses its own move numbers.
  const order = new Map();
  for (const f of (journey && journey.flows) || []) if (!order.has(keyOf(f))) order.set(keyOf(f), order.size + 1);
  const played = run ? run.played : [];
  const now = played[played.length - 1];
  const touched = new Set();
  played.forEach((m, i) => {
    for (const id of [m.from, m.to, m.focus]) if (id) touched.add(id);
    if (m.from && m.to && !m.back && !order.has(keyOf(m))) order.set(keyOf(m), i + 1);
  });
  const edges = ((flows && flows.edges) || []).map((e) => ({ ...e }));
  const known = new Set(edges.map(keyOf));
  for (const t of topology.edges) {
    if (known.has(keyOf(t))) edges.find((e) => keyOf(e) === keyOf(t)).why = t.why;
    else { edges.push({ ...t, count: 0, kinds: {}, recent: [] }); known.add(keyOf(t)); }
  }
  for (const m of played) {
    if (m.from && m.to && !m.back && !known.has(keyOf(m))) { edges.push({ from: m.from, to: m.to, count: 0, kinds: {}, recent: [] }); known.add(keyOf(m)); }
  }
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
    const linked = selected && (e.from === selected || e.to === selected);
    const on = n != null || key === picked || linked;
    const dim = (journey || run || selected) && !on;
    const { tint } = look(e.from);
    const path = sv('path', { d, class: `m-edge clickable ${tint}${on ? ' on' : ''}${dim ? ' dim' : ''}${e.count || n != null ? '' : ' may'}`,
      'stroke-width': (run ? (n != null ? 2.4 : 1.1) : e.count ? 1.4 + 5 * Math.sqrt(e.count / max) : 1.1).toFixed(1),
      'marker-end': `url(#${on ? (tint ? `m-arrow-${tint}` : 'm-arrow-on') : 'm-arrow'})` });
    const title = sv('title');
    title.textContent = `${e.from} → ${e.to}: ` + (e.count ? `${e.count} in ${windowName}` : 'no work yet') +
      (e.why ? `\n${e.why.join('\n')}` : '') + Object.entries(e.kinds || {}).map(([k, v]) => `\n${k} ${v}`).join('');
    path.append(title);
    path.addEventListener('click', () => { picked = key; selected = null; draw(); renderSide(); });
    edgeLayer.append(path);
    edgeEls.set(key, path);
    if (n != null) {
      try {
        const p = path.getPointAtLength(path.getTotalLength() * 0.5);
        labelLayer.append(sv('circle', { cx: p.x, cy: p.y, r: 9, class: `m-step ${tint}` }));
        const t = sv('text', { x: p.x, y: p.y + 3.5, class: 'm-step-n', 'text-anchor': 'middle' });
        t.textContent = n;
        labelLayer.append(t);
      } catch (err) { /* not laid out yet */ }
    }
  }
  for (const { x, y, n } of pos.values()) {
    const used = selected ? n.id === selected || edges.some((e) => (e.from === selected && e.to === n.id) || (e.to === selected && e.from === n.id))
      : run ? touched.has(n.id) : !journey || (journey.flows || []).some((f) => f.from === n.id || f.to === n.id);
    const busy = now && !run.finished && (now.back ? now.to === n.id : (now.to || now.focus) === n.id);
    const g = sv('g', { class: `m-node clickable k-${n.kind} ${look(n.id).tint}${used ? '' : ' dim'}${busy ? (now.wait ? ' now wait' : ' now') : ''}${n.id === selected ? ' sel' : ''}`,
      transform: `translate(${x},${y})` });
    g.addEventListener('click', () => { selected = selected === n.id ? null : n.id; picked = null; draw(); renderSide(); });
    g.append(sv('rect', { width: W, height: H, rx: 8 }));
    g.append(tile(n.id, 7, (H - 28) / 2, 28));
    const k = sv('text', { x: 43, y: 15, class: 'kind' });
    k.textContent = KIND_LABEL[n.kind] || n.kind;
    const l = sv('text', { x: 43, y: 32 });
    l.textContent = trim(n.label, 23);
    const c = sv('text', { x: W - 8, y: 15, class: 'n', 'text-anchor': 'end' });
    c.textContent = n.count ? String(n.count) : '';
    const title = sv('title');
    title.textContent = `${n.label} (${KIND_LABEL[n.kind] || n.kind})${n.about ? '\n' + n.about : ''}`;
    g.append(k, l, c, title);
    nodeLayer.append(g);
  }
  svg.append(edgeLayer, nodeLayer, labelLayer);
}

/** Orders each column by where its neighbours stand, so fewer edges cross. People and robots stay in their groups. */
function untangle(columns, tallest) {
  const near = new Map();
  for (const e of topology.edges) {
    (near.get(e.from) || near.set(e.from, []).get(e.from)).push(e.to);
    (near.get(e.to) || near.set(e.to, []).get(e.to)).push(e.from);
  }
  const at = new Map();
  const place = (col) => col.forEach((n, r) => at.set(n.id, r + (tallest - col.length) / 2));
  columns.forEach(place);
  for (let pass = 0; pass < 4; pass++) {
    const list = pass % 2 ? [...columns].reverse() : columns;
    for (const col of list) {
      const mid = (n) => {
        const ys = (near.get(n.id) || []).filter((id) => at.has(id) && !col.some((c) => c.id === id)).map((id) => at.get(id));
        return ys.length ? ys.reduce((a, b) => a + b, 0) / ys.length : at.get(n.id);
      };
      const group = (n) => (col.some((c) => c.kind === 'robot') ? ['role', 'person', 'robot'].indexOf(n.kind) : 0);
      const want = new Map(col.map((n) => [n.id, mid(n)]));
      col.sort((a, b) => group(a) - group(b) || want.get(a.id) - want.get(b.id) || a.label.localeCompare(b.label));
      place(col);
    }
  }
}

// ------------------------------------------------------------------------------------------- started by hand

/** Buttons for the work the application lets a person start. Hidden when it offers none. */
async function startPanel() {
  if (startsLoaded || !state.info?.demoMode) return;
  startsLoaded = true;
  let list = [];
  try { list = await api('api/demo/starts'); } catch (e) { console.warn(e); startsLoaded = false; return; }
  if (!list.length) return;
  const box = $('#map-starts');
  const caption = el('p', { class: 'hint sc-caption', text: 'Start one request and watch who handles it. Nothing else has to be running.' });
  const step = el('input', { type: 'checkbox', id: 'map-by-hand' });
  step.addEventListener('change', () => { byHand = step.checked; renderSide(); play(); });
  box.replaceChildren(el('h3', { text: 'Start' }),
    ...list.map((s) => el('button', { type: 'button', class: 'sc-btn', text: s.label, title: s.caption, onclick: async (ev) => {
      const b = ev.currentTarget;
      b.disabled = true;
      caption.textContent = s.caption;
      try { await begin(s); } catch (e) { caption.textContent = `Could not start it: ${e.message}`; } finally { b.disabled = false; }
    } })),
    el('label', { class: 'sc-traffic', title: 'The map moves on only when you press Next. The system itself does not wait.' }, step, el('span', { text: 'one step at a time' })),
    caption);
  box.hidden = false;
}

async function begin(s) {
  recent = [];
  const started = await api('api/demo/start', { method: 'POST', body: JSON.stringify({ name: s.name }) });
  run = new Run(started, topology.steps);
  run.title = s.label;
  run.description = s.description;
  journey = null; picked = null; selected = null; tasks = [];
  clearTimeout(player);
  player = null;
  // Notices can arrive before the answer to the start does.
  for (const a of recent) run.add(a);
  if (location.hash !== '#/map') go('map');
  draw();
  renderSide();
  play();
}

/** Plays the next move now, or after a pause when moves follow each other. */
function play() {
  if (player || byHand || !run || !run.waiting) return;
  player = setTimeout(() => { player = null; next(); play(); }, run.shown ? PLAY_MS : 150);
}

function next() {
  if (!run || !run.waiting) return;
  const m = run.moves[run.shown++];
  if (state.view === 'map') {
    draw();
    if (m.from && m.to) {
      const path = edgeEls.get(m.back ? `${m.to}\u0000${m.from}` : `${m.from}\u0000${m.to}`);
      if (path) pulse(path, m.back);
    }
  }
  if (m.person) loadTasks();
  if (m.answered) tasks = [];
  renderSide();
}

/** The tasks this request has waiting for a person. */
async function loadTasks() {
  const mine = run;
  try {
    const all = await api('api/demo/tasks');
    if (run !== mine) return;
    tasks = all.filter((t) => mine.owns({ entityType: 'inbox', entityId: t.taskId }));
    renderSide();
  } catch (e) { console.warn(e); }
}

async function decide(task, approve) {
  let message;
  try {
    const r = await api('api/demo/decide', { method: 'POST', body: JSON.stringify({ taskId: task.taskId, approve }) });
    if (r.done) tasks = tasks.filter((t) => t !== task);
    else message = r.message;
  } catch (e) { message = e.message; }
  task.error = message;
  renderSide();
}

function taskCard(t) {
  const who = t.assignee ? t.assignee.replace('person:', '') : `the ${t.role} inbox`;
  const d = t.details || {};
  const facts = Object.entries(d.args && typeof d.args === 'object' ? d.args : d).filter(([, v]) => v != null && typeof v !== 'object');
  return el('div', { class: 'run-task' },
    el('b', { text: `Waiting for ${who}` }),
    el('div', { text: t.title }),
    facts.length ? el('dl', {}, ...facts.slice(0, 6).flatMap(([k, v]) => [el('dt', { text: k }), el('dd', { text: trim(String(v), 60) })])) : null,
    el('div', { class: 'hint', text: 'The work stops here until someone answers. ' + (state.info?.answersTasks ? `Answer as ${who}:` : 'Answer it in the console.') }),
    !state.info?.answersTasks ? null : el('div', { class: 'run-actions' },
      el('button', { class: 'btn', type: 'button', text: 'Approve', onclick: () => decide(t, true) }),
      el('button', { class: 'btn', type: 'button', text: 'Reject', onclick: () => decide(t, false) })),
    t.error ? el('div', { class: 'run-bad', text: t.error }) : null);
}

function runStory() {
  const parts = [el('div', { class: 'detail-head sub' }, el('h3', { text: run.title }),
    el('button', { class: 'link', type: 'button', text: 'clear', onclick: () => { run = null; tasks = []; clearTimeout(player); player = null; draw(); renderSide(); } }))];
  if (run.description) parts.push(el('p', { class: 'run-about', text: run.description }));
  parts.push(el('p', { class: 'hint', text: run.note }));
  for (const t of tasks) parts.push(taskCard(t));
  if (byHand && !run.finished) {
    parts.push(el('div', { class: 'run-actions' }, el('button', { class: 'btn', type: 'button', disabled: run.waiting ? null : '', text: 'Next', onclick: next }),
      el('span', { class: 'hint', text: run.waiting ? `${run.waiting} more so far` : 'waiting for the system' })));
  }
  parts.push(el('div', { class: 'run-steps', text: 'Steps' }));
  const list = el('ol', { class: 'journey story', 'aria-live': 'polite' }, ...run.played.map((m, i) =>
    el('li', { class: (m.bad ? 'run-bad' : '') + (i === run.shown - 1 && !run.finished ? ' now' : '') }, inlineTile(m.from || m.focus), el('span', { text: m.text }))));
  parts.push(list);
  if (run.finished) {
    parts.push(el('p', {}, el('button', { class: 'link', type: 'button', text: run.entityType === 'workflow' ? 'Open every step of this workflow' : 'Open this conversation',
      onclick: () => go(run.entityType === 'workflow' ? 'workflows' : 'sessions', run.entityId) })));
  }
  return parts;
}

/** What a participant is, whom it hands work to and who hands work to it. */
function about(id) {
  const n = topology.nodes.find((x) => x.id === id) || { id, kind: id.split(':')[0], label: id.slice(id.indexOf(':') + 1) };
  const name = (x) => x.slice(x.indexOf(':') + 1);
  const rows = (list, end) => el('ul', {}, ...list.map((e) => el('li', {},
    el('button', { class: 'link', type: 'button', text: name(e[end]), onclick: () => { selected = e[end]; draw(); renderSide(); } }),
    el('span', { class: 'dim', text: ` ${e.why.join('; ')}` }))));
  const out = topology.edges.filter((e) => e.from === id), into = topology.edges.filter((e) => e.to === id);
  return [el('div', { class: 'detail-head sub' }, el('h3', {}, inlineTile(id, 22), el('span', { text: n.name || n.label })),
    el('button', { class: 'link', type: 'button', text: 'close', onclick: () => { selected = null; draw(); renderSide(); } })),
  el('p', { class: 'hint', text: KIND_LABEL[n.kind] + (n.model ? ` · model ${n.model}` : '') }),
  n.about ? el('p', { text: n.about }) : null,
  out.length ? el('div', { class: 'hint', text: 'Hands work to' }) : null, out.length ? rows(out, 'to') : null,
  into.length ? el('div', { class: 'hint', text: 'Gets work from' }) : null, into.length ? rows(into, 'from') : null].filter(Boolean);
}

/** A dot that runs along an edge when work passes along it; backwards for an answer. */
function pulse(path, back) {
  if (pulses.length > 80 || reducedMotion()) return;
  let len;
  try { len = path.getTotalLength(); } catch (e) { return; }
  const tint = [...path.classList].find((c) => c.startsWith('tint-')) || '';
  const dot = sv('circle', { r: 5, class: `m-pulse ${tint}` });
  path.parentNode.append(dot);
  pulses.push({ dot, path, len, back, start: performance.now() });
  if (!raf) raf = requestAnimationFrame(step);
}

function step(now) {
  raf = 0;
  for (let i = pulses.length - 1; i >= 0; i--) {
    const p = pulses[i];
    const t = (now - p.start) / 900;
    if (t >= 1 || !p.path.isConnected) { p.dot.remove(); pulses.splice(i, 1); continue; }
    const pt = p.path.getPointAtLength(p.len * (p.back ? 1 - t : t));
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
  if (selected) parts.push(...about(selected));
  if (run) parts.push(...runStory());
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
  const may = picked && !e && topology.edges.find((x) => keyOf(x) === picked);
  if (may) {
    parts.push(el('p', {}, el('b', { text: `${may.from} → ${may.to}` })));
    parts.push(el('p', { class: 'hint', text: `No work has passed here in the last ${windowName}. ${may.why.join('; ')}.` }));
  }
  if (!parts.length) {
    parts.push(el('p', { class: 'hint', text: 'Read it left to right: the application or a trigger starts a workflow; the workflow hands each step to an agent, a tool, an outside system, a person or a robot; agents choose their own tools and can ask each other. Click any box to see what it is.' }));
    parts.push(el('p', { class: 'hint', text: 'Click an edge to see the instances that used it, then "follow" one to number its journey across the map. A pulse runs along an edge each time work passes along it.' }));
  }
  // Only the steps scroll, so the description stays in view. A new step brings the list to its end; otherwise the
  // list stays where the reader left it.
  const before = side.querySelector('.story')?.scrollTop || 0;
  side.replaceChildren(...parts);
  const story = side.querySelector('.story');
  if (story) {
    const isNew = story.childElementCount !== storyLength;
    storyLength = story.childElementCount;
    story.scrollTop = isNew ? story.scrollHeight : before;
  }
}
