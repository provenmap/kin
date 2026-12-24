// The live floor: one band per cluster node, with every live session, workflow instance and robot as a dot inside
// it, coloured by state. Counters with their last 15 minutes run along the top. When a node stops, its dots wait in
// a "no node yet" band and fly to their new node when they start there.
//
// Drawn on a Canvas, so a few thousand dots stay smooth. #/floor?simulate=1000 draws simulated entities instead of
// the real ones, with a working "Stop node", to try the floor at scale without a cluster.

import { $, el, sv, api, state, shortNode, ago, trim, palette, reducedMotion } from './ui.js';
import { register, go } from './router.js';
import { costStrip } from './costs.js';

const COUNTERS = [
  ['sessionsActive', 'Sessions active', 'sessions with a turn in progress'],
  ['workflowsRunning', 'Workflows running', 'instances not yet finished'],
  ['tasksWaiting', 'Tasks for people', 'open tasks held by a person or a role inbox'],
  ['robotsBusy', 'Robots busy', 'robots doing a task'],
  ['tokensPerMinute', 'Tokens / min', 'model tokens in the last minute'],
  ['spendToday', 'Spend today', 'model cost since midnight UTC, as seen by this viewer'],
];
const GROUPS = [['w', 'workflows'], ['s', 'sessions'], ['r', 'robots']];
const LOST = '(no node)';

const R = 4;          // dot radius
const PITCH = 11;     // distance between dots
const LABEL_W = 92;   // group labels on the left of a band
const HEAD = 30;      // band header
const PAD = 12;

const canvas = $('#floor-canvas');
const ctx = canvas.getContext('2d');
const tip = $('#floor-tip');

const dots = new Map();   // "t/id" -> {t, id, name, node, state, at, subject, x, y, tx, ty, alpha, movedAt, from}
let bands = [];           // [{node, y, h, member, buttons: [{x, y, w, h, action}]}]
let data = null;
let timer = null;
let raf = 0;
let sim = null;
let visible = false;
let hover = null;
const stopping = new Map(); // node address -> when "Stop node" was pressed; its band is outlined until it is gone

register('floor', {
  show(args, query) {
    visible = true;
    const n = Number(query.get('simulate') || 0);
    if (n > 0 && (!sim || sim.n !== n)) sim = simulation(n);
    if (!n) sim = null;
    $('#floor-sim').hidden = !sim;
    poll();
    costs();
    failover();
    scenarioPanel();
    clearInterval(timer);
    let ticks = 0;
    timer = setInterval(() => {
      if (state.paused) return;
      poll();
      if (++ticks % 5 === 0) { costs(); failover(); scenarioPanel(); }
    }, 1000);
    kick();
  },
  hide() {
    visible = false;
    clearInterval(timer);
    timer = null;
    tip.hidden = true;
  },
});

async function poll() {
  let d;
  if (sim) d = sim.tick();
  else {
    try { d = await api('api/overview'); } catch (e) { console.warn(e); return; }
  }
  if (!visible || state.paused) return;
  data = d;
  renderCounters(d);
  merge(d);
  kick();
}

async function costs() {
  const box = $('#floor-costs');
  if (sim) { box.hidden = true; return; }
  try {
    const d = await api('api/agents');
    if (!visible || state.paused) return;
    box.hidden = false;
    box.replaceChildren(...costStrip(d));
  } catch (e) { console.warn(e); }
}

// ------------------------------------------------------------------------------------------- failover

/** What moved node since the viewer started, and what the journal says it cost: steps done twice, model calls made
 *  again. Shown once anything has moved. */
async function failover() {
  const box = $('#floor-failover');
  if (sim) { box.hidden = true; return; }
  let d;
  try { d = await api('api/failover'); } catch (e) { console.warn(e); return; }
  if (!visible || state.paused) return;
  if (!d.moved) { box.hidden = true; return; }
  box.hidden = false;
  const recent = d.moves.slice(-8).reverse();
  box.replaceChildren(
    el('h3', { text: 'After a node stopped' }),
    el('div', { class: 'fo-stats' },
      stat(d.moved, 'moved to another node', 'Sessions, workflow instances and robots that now run on a different node than before'),
      stat(d.stepsRedone, 'steps redone', `Workflow steps that finished twice, from the journal of the ${d.workflowsChecked} workflow instances that moved. A step that finished is not run again, so this should be 0.`),
      stat(d.modelCallsMadeAgain, 'model calls made again', 'Sessions that moved while a model call was in flight. Nothing was recorded for that call, so it was made again on the new node.')),
    el('ul', { class: 'fo-list' }, ...recent.map((m) => el('li', {},
      el('a', { href: m.entityType === 'workflow' ? `#/workflows/${encodeURIComponent(m.entityId)}` : m.entityType === 'session' ? `#/sessions/${encodeURIComponent(m.entityId)}` : '#/participants',
        class: 'mono', text: trim(m.entityId, 44) }),
      el('span', { class: 'dim', text: ` ${shortNode(m.from)} → ${shortNode(m.to)} · ${ago(m.at)} · last event on the old node: ${m.lastKind || "none"}` })))));
}

function stat(n, label, help) {
  return el('div', { class: 'fo-stat', title: help }, el('b', { text: String(n ?? '–') }), el('span', { text: label }));
}

// ------------------------------------------------------------------------------------------- scenario panel

let scenariosLoaded = false;

/** Demo mode only: a traffic slider and one button per scenario, each with a caption saying what to watch. */
async function scenarioPanel() {
  const box = $('#floor-scenarios');
  if (sim || !state.info?.demoMode) { box.hidden = true; return; }
  if (scenariosLoaded) return;
  scenariosLoaded = true;
  let list = [];
  let traffic = -1;
  try {
    [list, { perMinute: traffic }] = await Promise.all([api('api/demo/scenarios'), api('api/demo/traffic')]);
  } catch (e) { console.warn(e); scenariosLoaded = false; return; }
  const caption = el('p', { class: 'hint sc-caption', text: 'Pick a scenario. Each says what to watch.' });
  const result = el('p', { class: 'sc-result', role: 'status' });
  const say = (sc, note) => { caption.textContent = sc; result.textContent = note || ''; };
  const parts = [el('h3', { text: 'Scenarios' })];
  if (traffic > 0) {
    const out = el('output', { text: `${Math.round(traffic)} a minute` });
    const slider = el('input', { type: 'range', min: '1', max: '50', value: String(Math.min(50, Math.max(1, Math.round(traffic)))),
      'aria-label': 'Return requests a minute' });
    const set = async (v) => {
      out.textContent = `${v} a minute`;
      slider.value = String(v);
      const r = await fetch('api/demo/traffic', { method: 'POST', body: JSON.stringify({ perMinute: Number(v) }) });
      if (!r.ok) say('', await r.text());
    };
    slider.addEventListener('change', () => set(slider.value));
    slider.addEventListener('input', () => { out.textContent = `${slider.value} a minute`; });
    parts.push(el('label', { class: 'sc-traffic' }, el('span', { text: 'Return requests' }), slider, out));
    parts.push(button('Raise traffic', 'Sets traffic to 30 return requests a minute. Watch the counters climb and more dots appear on every node.',
      () => set(30)));
  }
  parts.push(button('Stop a node', 'Halts a node that is not serving this viewer, like a crash. Its band is outlined, its dots fade, then '
    + 'each moves to a live node wearing a ring. The panel below counts what moved and what was done twice.', () => {
    const target = (data?.members || []).find((m) => m.address !== data.self && m.status === 'Up' && !m.unreachable);
    if (!target) return 'No other node is up';
    stopNode(target.address, true);
    return `Stopping ${shortNode(target.address)}`;
  }));
  parts.push(button('Robot fault', 'The busiest robot faults on its current or next task. The step waiting on it retries or fails, as its '
    + 'workflow says; the robot shows as faulted in Participants.', async () => {
    const robots = [...dots.values()].filter((d) => d.t === 'r' && !d.gone);
    const robot = robots.find((r) => r.state === 'running' || r.state === 'waiting') || robots[0];
    if (!robot) return 'No robot yet';
    const r = await fetch('api/demo/robot-fault', { method: 'POST', body: JSON.stringify({ robotId: robot.id }) });
    return r.ok ? `${robot.id} will fault` : await r.text();
  }));
  for (const sc of list) {
    parts.push(button(sc.label, sc.caption, async () => {
      const r = await fetch('api/demo/scenario', { method: 'POST', body: JSON.stringify({ name: sc.name }) });
      if (!r.ok) return await r.text();
      const d = await r.json();
      if (d.report) setTimeout(() => go('replay', d.report), 1500);
      return d.note;
    }));
  }
  parts.push(caption, result);
  box.replaceChildren(...parts);
  box.hidden = false;

  function button(label, help, run) {
    return el('button', { type: 'button', class: 'sc-btn', text: label, title: help,
      onclick: async (ev) => {
        ev.target.disabled = true;
        say(help, 'Working…');
        try { say(help, await run()); } catch (e) { say(help, e.message); } finally { ev.target.disabled = false; }
      } });
  }
}

// ------------------------------------------------------------------------------------------- counters

function renderCounters(d) {
  const wrap = $('#floor-counters');
  if (!wrap.children.length) {
    wrap.replaceChildren(...COUNTERS.map(([key, label, help]) => el('div', { class: 'counter', 'data-key': key, title: help },
      el('div', { class: 'label', text: label }),
      el('div', { class: 'value', text: '–' }),
      sv('svg', { class: 'spark', viewBox: '0 0 120 28', preserveAspectRatio: 'none' }))));
  }
  for (const [key] of COUNTERS) {
    const box = wrap.querySelector(`[data-key="${key}"]`);
    const v = d.counters[key] ?? 0;
    box.querySelector('.value').textContent = key === 'spendToday' ? Number(v).toFixed(4)
      : key === 'tokensPerMinute' && v >= 10000 ? `${(v / 1000).toFixed(1)}k` : String(Math.round(v));
    spark(box.querySelector('.spark'), (d.series || {})[key] || []);
  }
  const since = d.since ? new Date(d.since) : null;
  $('#floor-note').textContent = sim ? `Simulated: ${sim.n} entities on ${sim.nodes.length} nodes. Nothing here is real.`
    : since ? `Counters and dots count what this viewer has heard since ${since.toLocaleTimeString([], { hour12: false })}. Sparklines show the last 15 minutes.` : '';
}

function spark(svg, values) {
  const pts = values.map((v, i) => [i, v]).filter(([, v]) => v != null);
  svg.replaceChildren();
  if (pts.length < 2) return;
  const max = Math.max(1e-9, ...pts.map(([, v]) => v));
  const n = values.length - 1 || 1;
  const xy = pts.map(([i, v]) => `${(i / n) * 120},${26 - (v / max) * 24}`);
  svg.append(sv('path', { d: `M${xy[0]} L${xy.slice(1).join(' ')} L${(pts[pts.length - 1][0] / n) * 120},28 L${(pts[0][0] / n) * 120},28 Z`, class: 'area' }));
  svg.append(sv('polyline', { points: xy.join(' '), class: 'line' }));
}

// ------------------------------------------------------------------------------------------- dots

function merge(d) {
  const members = new Set((d.members || []).map((m) => m.address));
  const seen = new Set();
  const now = performance.now();
  for (const [t, id, node, st, name, at, subject] of d.entities) {
    const key = `${t}/${id}`;
    seen.add(key);
    const home = members.has(node) ? node : LOST;
    const old = dots.get(key);
    if (!old) {
      dots.set(key, { t, id, name, node: home, state: st || 'idle', at, subject, x: null, y: null, tx: 0, ty: 0, alpha: 0, movedAt: -1e9 });
    } else {
      if (old.node !== home) { old.movedAt = now; old.from = old.node; }
      Object.assign(old, { node: home, state: st || 'idle', name, at, subject });
    }
  }
  for (const [key, dot] of dots) if (!seen.has(key)) dot.gone = true;
  layout();
}

/** Places bands and gives every dot its target. Order inside a group is by id, so a dot keeps its place. */
function layout() {
  const width = canvas.clientWidth || 800;
  const perRow = Math.max(8, Math.floor((width - LABEL_W - 2 * PAD) / PITCH));
  const members = [...((data && data.members) || [])].sort((a, b) => a.address.localeCompare(b.address));
  const byNode = new Map(members.map((m) => [m.address, { w: [], s: [], r: [] }]));
  for (const dot of dots.values()) {
    if (dot.gone) continue;
    if (!byNode.has(dot.node)) byNode.set(dot.node, { w: [], s: [], r: [] });
    byNode.get(dot.node)[dot.t].push(dot);
  }
  let y = 0;
  bands = [];
  for (const [node, groups] of byNode) {
    const member = members.find((m) => m.address === node);
    if (node === LOST && !groups.w.length && !groups.s.length && !groups.r.length) continue;
    const band = { node, member, y, groups, buttons: [] };
    let gy = y + HEAD;
    band.rows = [];
    for (const [t, label] of GROUPS) {
      const list = groups[t].sort((a, b) => a.id.localeCompare(b.id));
      if (!list.length && t === 'r') continue;
      const rows = Math.max(1, Math.ceil(list.length / perRow));
      band.rows.push({ label, y: gy, n: list.length });
      list.forEach((dot, i) => {
        dot.tx = LABEL_W + PAD + (i % perRow) * PITCH + R;
        dot.ty = gy + Math.floor(i / perRow) * PITCH + R + 3;
      });
      gy += rows * PITCH + 10;
    }
    band.h = gy - y + 6;
    bands.push(band);
    y += band.h + 8;
  }
  describeBands();
  const height = Math.max(y, 120);
  const dpr = window.devicePixelRatio || 1;
  if (canvas.height !== Math.round(height * dpr) || canvas.width !== Math.round(width * dpr)) {
    canvas.style.height = `${height}px`;
    canvas.width = Math.round(width * dpr);
    canvas.height = Math.round(height * dpr);
  }
}

/** The floor in words, for screen readers: the canvas itself is one image. */
function describeBands() {
  const box = $('#floor-sr');
  if (!box) return;
  const lines = bands.map((b) => {
    const m = b.member;
    const all = [...b.groups.w, ...b.groups.s, ...b.groups.r];
    const by = {};
    for (const d of all) by[d.state] = (by[d.state] || 0) + 1;
    const status = b.node === LOST ? 'no node yet' : !m ? 'gone' : m.unreachable ? 'unreachable' : m.status;
    return `${b.node === LOST ? 'Waiting for a node' : shortNode(b.node)} (${status}): ${b.groups.w.length} workflows, `
      + `${b.groups.s.length} sessions, ${b.groups.r.length} robots; `
      + (Object.entries(by).map(([k, v]) => `${v} ${k}`).join(', ') || 'nothing live');
  });
  const text = lines.join('. ');
  if (box.dataset.text === text) return;
  box.dataset.text = text;
  box.replaceChildren(...lines.map((l) => el('li', { text: l })));
}

function kick() {
  if (!raf && visible) raf = requestAnimationFrame(frame);
}

function frame() {
  raf = 0;
  if (!visible) return;
  const busy = draw();
  if (busy) kick();
}

/** Draws one frame. Returns whether anything is still moving. */
function draw() {
  const c = palette();
  const dpr = window.devicePixelRatio || 1;
  const width = canvas.width / dpr;
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, width, canvas.height / dpr);
  const now = performance.now();
  let moving = false;

  const downBands = new Set();
  for (const b of bands) {
    const m = b.member;
    const down = !m || m.unreachable || (m.status !== 'Up' && m.status !== 'WeaklyUp');
    if (b.node === LOST || down) downBands.add(b.node);
    // A node being stopped is outlined in red until it is gone, so the room sees which one before its dots move.
    const going = stopping.has(b.node) && !down;
    if (stopping.has(b.node) && (down || now - stopping.get(b.node) > 30000)) stopping.delete(b.node);
    ctx.fillStyle = b.node === LOST || down ? c.downBg : c.panel;
    ctx.strokeStyle = going ? c.failed : b.node === state.info?.node ? c.accent : c.line;
    ctx.lineWidth = going ? 3 : 1;
    roundRect(going ? 1.5 : 0.5, b.y + (going ? 1.5 : 0.5), width - (going ? 3 : 1), b.h - (going ? 2 : 0), 10);
    ctx.fill();
    ctx.stroke();
    if (going) moving = true;
    ctx.fillStyle = c.ink;
    ctx.font = `600 13px ${getComputedStyle(document.body).getPropertyValue('--mono')}`;
    ctx.textBaseline = 'middle';
    const title = b.node === LOST ? 'No node yet' : shortNode(b.node);
    ctx.fillText(title, PAD, b.y + HEAD / 2 + 2);
    let x = PAD + ctx.measureText(title).width + 12;
    ctx.font = `12px ${getComputedStyle(document.body).getPropertyValue('--sans')}`;
    const status = b.node === LOST ? 'their node stopped; each starts on another node when it is next needed'
      : going ? 'stopping…' : m.unreachable ? 'unreachable' : m.status;
    ctx.fillStyle = b.node === LOST || down ? c.failed : c.finished;
    ctx.fillText(status, x, b.y + HEAD / 2 + 2);
    x += ctx.measureText(status).width + 14;
    ctx.fillStyle = c.dim;
    const counts = `${b.groups.w.length} workflows · ${b.groups.s.length} sessions` + (b.groups.r.length ? ` · ${b.groups.r.length} robots` : '')
      + (b.node === state.info?.node ? ' · this viewer' : '');
    ctx.fillText(counts, x, b.y + HEAD / 2 + 2);
    b.buttons = [];
    if (data && data.demoMode && m && !down && b.node !== (data.self)) {
      const label = 'Stop node';
      const w = ctx.measureText(label).width + 20;
      const bx = width - PAD - w, by = b.y + 6;
      ctx.strokeStyle = c.failed;
      ctx.fillStyle = c.panel;
      roundRect(bx, by, w, 20, 5);
      ctx.fill();
      ctx.stroke();
      ctx.fillStyle = c.failed;
      ctx.fillText(label, bx + 10, by + 10.5);
      b.buttons.push({ x: bx, y: by, w, h: 20, action: () => stopNode(b.node) });
    }
    ctx.fillStyle = c.dim;
    ctx.font = `11px ${getComputedStyle(document.body).getPropertyValue('--sans')}`;
    for (const r of b.rows) ctx.fillText(`${r.label} ${r.n}`, PAD, r.y + R + 3);
  }

  // Dots, batched by colour so a thousand of them are a handful of fills.
  const byColour = new Map();
  const rings = [];
  for (const [key, dot] of dots) {
    if (dot.gone) {
      dot.alpha -= 0.08;
      if (dot.alpha <= 0) { dots.delete(key); continue; }
      moving = true;
    } else if (dot.alpha < 1) { dot.alpha = Math.min(1, dot.alpha + 0.08); moving = true; }
    if (dot.x == null) { dot.x = dot.tx; dot.y = dot.ty; }
    const dx = dot.tx - dot.x, dy = dot.ty - dot.y;
    if (Math.abs(dx) > 0.3 || Math.abs(dy) > 0.3) {
      // A dot changing node travels slower, so the move can be followed.
      const k = reducedMotion() ? 1 : now - dot.movedAt < 2500 ? 0.06 : 0.2;
      dot.x += dx * k; dot.y += dy * k;
      moving = true;
    } else { dot.x = dot.tx; dot.y = dot.ty; }
    const colour = c[dot.state] || c.idle;
    // Dots on a node that is down are faded: they are not running anywhere until they start on another node.
    const alpha = dot.alpha * (dot.state === 'finished' ? 0.45 : 1) * (downBands.has(dot.node) ? 0.35 : 1);
    const k2 = `${colour}|${alpha.toFixed(2)}`;
    (byColour.get(k2) || byColour.set(k2, { colour, alpha, list: [] }).get(k2)).list.push(dot);
    if (now - dot.movedAt < 4000) { rings.push(dot); moving = true; }
  }
  for (const { colour, alpha, list } of byColour.values()) {
    ctx.globalAlpha = alpha;
    ctx.fillStyle = colour;
    ctx.beginPath();
    for (const d of list) { ctx.moveTo(d.x + R, d.y); ctx.arc(d.x, d.y, R, 0, Math.PI * 2); }
    ctx.fill();
  }
  ctx.globalAlpha = 1;
  // A dot that just changed node wears a ring for a few seconds.
  ctx.strokeStyle = c.accent;
  ctx.lineWidth = 1.5;
  for (const d of rings) {
    const t = (now - d.movedAt) / 4000;
    ctx.globalAlpha = 1 - t;
    ctx.beginPath();
    ctx.arc(d.x, d.y, R + 2 + 5 * t, 0, Math.PI * 2);
    ctx.stroke();
  }
  ctx.globalAlpha = 1;
  if (hover && dots.get(hover)) {
    const d = dots.get(hover);
    ctx.strokeStyle = c.ink;
    ctx.lineWidth = 1.5;
    ctx.beginPath();
    ctx.arc(d.x, d.y, R + 2.5, 0, Math.PI * 2);
    ctx.stroke();
  }
  return moving;
}

function roundRect(x, y, w, h, r) {
  ctx.beginPath();
  ctx.moveTo(x + r, y);
  ctx.arcTo(x + w, y, x + w, y + h, r);
  ctx.arcTo(x + w, y + h, x, y + h, r);
  ctx.arcTo(x, y + h, x, y, r);
  ctx.arcTo(x, y, x + w, y, r);
  ctx.closePath();
}

// ------------------------------------------------------------------------------------------- pointer

function at(ev) {
  const r = canvas.getBoundingClientRect();
  return { x: ev.clientX - r.left, y: ev.clientY - r.top };
}

function dotAt(p) {
  let best = null, bestD = (PITCH / 2) ** 2;
  for (const [key, d] of dots) {
    if (d.gone) continue;
    const dd = (d.x - p.x) ** 2 + (d.y - p.y) ** 2;
    if (dd <= bestD) { best = key; bestD = dd; }
  }
  return best;
}

function buttonAt(p) {
  for (const b of bands) for (const btn of b.buttons) {
    if (p.x >= btn.x && p.x <= btn.x + btn.w && p.y >= btn.y && p.y <= btn.y + btn.h) return btn;
  }
  return null;
}

canvas.addEventListener('mousemove', (ev) => {
  const p = at(ev);
  const key = dotAt(p);
  canvas.style.cursor = key || buttonAt(p) ? 'pointer' : 'default';
  if (key !== hover) { hover = key; kick(); }
  if (!key) { tip.hidden = true; return; }
  const d = dots.get(key);
  const kind = { w: 'workflow', s: 'session', r: 'robot' }[d.t];
  tip.replaceChildren(
    el('b', { text: `${kind} ${d.t === 's' ? d.id.slice(d.id.indexOf('|') + 1) : d.id}` }),
    el('div', { text: [d.name && d.name !== d.id ? d.name : null, d.state].filter(Boolean).join(' · ') }),
    el('div', { class: 'dim', text: [d.node === LOST ? 'no node yet' : shortNode(d.node), d.subject && `subject ${d.subject}`,
      d.at && `last heard ${ago(d.at)}`].filter(Boolean).join(' · ') }));
  tip.hidden = false;
  const wrap = canvas.parentElement.getBoundingClientRect();
  const x = Math.min(ev.clientX - wrap.left + 14, wrap.width - 260);
  tip.style.left = `${x}px`;
  tip.style.top = `${ev.clientY - wrap.top + canvas.parentElement.scrollTop + 14}px`;
});
canvas.addEventListener('mouseleave', () => { tip.hidden = true; hover = null; kick(); });
canvas.addEventListener('click', (ev) => {
  const p = at(ev);
  const btn = buttonAt(p);
  if (btn) { btn.action(); return; }
  const key = dotAt(p);
  if (!key || sim) return;
  const d = dots.get(key);
  if (d.t === 'w') go('workflows', d.id);
  else if (d.t === 's') go('sessions', d.id);
  else go('participants');
});
window.addEventListener('resize', () => { if (visible) { layout(); kick(); } });

async function stopNode(address, confirmed) {
  if (sim) { stopping.set(address, performance.now()); kick(); setTimeout(() => sim.stop(address), 1500); return; }
  if (!confirmed && !confirm(`Stop ${shortNode(address)}? Its JVM halts at once, like a crash. Its sessions and workflow instances move to the other nodes.`)) return;
  stopping.set(address, performance.now());
  kick();
  // A moment's pause so the outline is seen before the node goes.
  await new Promise((r) => setTimeout(r, 1500));
  const r = await fetch('api/demo/stop-node', { method: 'POST', body: JSON.stringify({ address }) });
  if (!r.ok) { stopping.delete(address); alert(await r.text()); }
}

// ------------------------------------------------------------------------------------------- simulation

/** A fake cluster for trying the floor at scale. Entities change state at random; a stopped node's entities wait a
 *  moment in the "no node yet" band and then start on the other nodes, as sharded entities do. */
function simulation(n) {
  const nodes = ['pekko://sim@10.0.0.1:2551', 'pekko://sim@10.0.0.2:2551', 'pekko://sim@10.0.0.3:2551'];
  const states = ['running', 'running', 'waiting', 'idle', 'idle', 'finished', 'retrying', 'failed'];
  const pick = (a) => a[Math.floor(Math.random() * a.length)];
  const ents = [];
  for (let i = 0; i < n; i++) {
    const t = i % 10 === 9 ? 'r' : i % 2 ? 's' : 'w';
    const id = t === 's' ? `returns-agent|sim-${i}` : t === 'w' ? `return-${i}` : `robot-${i}`;
    ents.push({ t, id, node: nodes[i % nodes.length], state: pick(states), name: t === 'w' ? 'returns' : t === 's' ? 'returns-agent' : id });
  }
  const down = new Map(); // node -> time it stopped
  const series = Object.fromEntries(COUNTERS.map(([k]) => [k, []]));
  let spend = 0;
  return {
    n, nodes,
    stop(node) { down.set(node, Date.now()); },
    tick() {
      const now = Date.now();
      const up = nodes.filter((x) => !down.has(x));
      const lost = (e) => !nodes.includes(e.node) || (down.has(e.node) && now - down.get(e.node) > 1500);
      for (const e of ents) {
        if (Math.random() < 0.03) e.state = pick(states);
        if (lost(e) && up.length && Math.random() < 0.25) e.node = pick(up);
      }
      for (const [node, t] of down) if (now - t > 8000) { nodes.splice(nodes.indexOf(node), 1); down.delete(node); }
      spend += Math.random() * 0.002;
      const busy = (t) => ents.filter((e) => e.t === t && /running|waiting|retrying/.test(e.state)).length;
      const counters = { sessionsActive: busy('s'), workflowsRunning: busy('w'), tasksWaiting: ents.filter((e) => e.state === 'waiting').length,
        robotsBusy: busy('r'), tokensPerMinute: Math.round(20000 + Math.random() * 8000), spendToday: spend };
      for (const [k] of COUNTERS) { series[k].push(counters[k]); if (series[k].length > 90) series[k].shift(); }
      return {
        demoMode: true, self: null, counters, series,
        members: [...nodes, ...down.keys()].filter((x, i, a) => a.indexOf(x) === i).map((address) => ({
          address, status: 'Up', unreachable: down.has(address), roles: [] })),
        entities: ents.map((e) => [e.t, e.id, lost(e) ? '(lost)' : e.node, e.state, e.name, null, null]),
      };
    },
  };
}
