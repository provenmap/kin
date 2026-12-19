// Workflow instances: the list, one instance's graph and steps, and the path an agent took in one of its steps.

import { $, el, sv, api, state, bus, time, took, shortNode, trim, debounce, sortedEntities, mergeList } from './ui.js';
import { register, go } from './router.js';
import { drawPath } from './session.js';

const wf = {
  selectedWf: null,
  wfData: null,
  wfPath: null,  // {wf, nodeId, stepKey}: the agent step whose path shows under the workflow graph
  wfExtra: { holders: {}, plans: {} }, // from the workflow's events: who holds each task node, the plan each plan node runs
};

register('workflows', {
  show(args) {
    loadWorkflows();
    const id = args[0];
    if (id && id !== wf.selectedWf) openWorkflow(id);
    else if (!id && wf.selectedWf) { wf.selectedWf = null; $('#wf-empty').hidden = false; $('#wf-detail').hidden = true; renderWfList(); }
  },
});

const selectWorkflow = (id) => go('workflows', id);

$('#wf-path-close').addEventListener('click', () => {
  wf.wfPath = null;
  $('#wf-path-box').hidden = true;
  if (wf.wfData && wf.wfData.spec) drawGraph(wf.wfData.spec, wf.wfData.status);
});

const refreshWf = debounce(() => wf.selectedWf && loadWorkflow(wf.selectedWf, true), 120);
const refreshList = debounce(() => state.view === 'workflows' && renderWfList(), 200);

bus.on('activity', (a) => {
  if (a.entityType !== 'workflow') return;
  refreshList();
  if (a.entityId === wf.selectedWf && state.view === 'workflows') {
    refreshWf();
    if (a.data && a.data.nodeId) ping(a.data.nodeId);
  }
});

function openWorkflow(id) {
  wf.selectedWf = id;
  renderWfList();
  loadWorkflow(id);
}

export async function loadWorkflows() {
  try { mergeList(state.workflows, await api('api/workflows')); } catch (e) { console.warn(e); }
  renderWfList();
}

function renderWfList() {
  const ul = $('#wf-list');
  const items = sortedEntities(state.workflows);
  $('#wf-count').textContent = items.length ? `(${items.length})` : '';
  ul.replaceChildren(...items.map((w) => {
    const li = el('li', { class: w.id === wf.selectedWf ? 'sel' : '', onclick: () => selectWorkflow(w.id) },
      el('span', { class: 'id', text: w.id }),
      el('span', { class: 'dim', text: w.at ? time(w.at) : '' }),
      el('span', { class: 'what', text: [w.name, w.lastKind].filter(Boolean).join(' · ') }));
    return li;
  }));
}

async function loadWorkflow(id, live) {
  let data;
  try { data = await api(`api/workflows/${encodeURIComponent(id)}`); } catch (e) { console.warn(e); return; }
  if (wf.selectedWf !== id) return;
  wf.wfData = data;
  $('#wf-empty').hidden = true;
  $('#wf-detail').hidden = false;
  const s = data.status;
  $('#wf-title').textContent = id;
  const badge = $('#wf-status');
  badge.textContent = s.status;
  badge.className = 'badge ' + ({ COMPLETED: 'ok', RUNNING: 'run', COMPENSATING: 'warn', FAILED: 'bad', CANCELLED: 'bad' }[s.status] || '');
  const node = state.entityNode.get(`workflow/${id}`);
  $('#wf-meta').textContent = [s.workflowId && `${s.workflowId} v${s.version}`, s.startedAt && `started ${time(s.startedAt)}`,
    s.finishedAt && `took ${took(s.startedAt, s.finishedAt)}`, node && `on ${shortNode(node)}`,
    s.startedBy && `started by ${s.startedBy}`].filter(Boolean).join(' · ');
  const parent = /^(.*)~([^~]+?)(~v\d+)?$/.exec(id);
  const back = $('#wf-parent');
  if (back) back.remove();
  if (parent && s.startedBy && s.startedBy.startsWith('plan:')) {
    $('#wf-meta').after(el('button', { id: 'wf-parent', class: 'link', type: 'button', text: `back to ${parent[1]}`,
      onclick: () => selectWorkflow(parent[1]) }));
  }
  await loadWfExtra(id, s);
  if (wf.selectedWf !== id) return;
  const fail = $('#wf-failure');
  fail.hidden = !s.failure;
  fail.textContent = s.failure ? `${s.failureKind}: ${s.failure}` : '';
  if (data.spec) drawGraph(data.spec, s);
  renderSteps(s);
  if (wf.wfPath && wf.wfPath.wf === id) loadStepPath();
  else $('#wf-path-box').hidden = true;
}

/** Who holds each task node and which plan each plan node runs, read from the workflow's own events. */
async function loadWfExtra(id, s) {
  const extra = { holders: {}, plans: {} };
  const hasTyped = (s.steps || []).some((x) => x.type === 'task' || x.type === 'plan');
  if (hasTyped) {
    try {
      const events = await api(`api/workflows/${encodeURIComponent(id)}/events`);
      const nodeOf = Object.fromEntries((s.steps || []).map((x) => [x.stepKey, x.nodeId]));
      for (const e of events) {
        const nodeId = nodeOf[e.stepKey];
        if (!nodeId) continue;
        if (e.type === 'TaskAssigned') extra.holders[nodeId] = e.participant;
        if (e.type === 'TaskDeclined') extra.holders[nodeId] = null;
        if (e.type === 'PlanAccepted') {
          extra.plans[nodeId] = { version: e.planVersion, child: `${id}~${e.stepKey}${e.planVersion > 1 ? '~v' + e.planVersion : ''}` };
        }
        if (e.type === 'PlanProposed' && e.needsApproval) extra.plans[nodeId] = { version: e.planVersion, child: null, waiting: true };
      }
    } catch (err) { console.warn(err); }
  }
  wf.wfExtra = extra;
}
function holderText(h) {
  if (!h) return '';
  return h.startsWith('role|') ? `in ${h.slice(5)} inbox` : h;
}

function selectAgentStep(nodeId, stepKey) {
  const data = wf.wfData;
  if (!data || !data.spec) return;
  wf.wfPath = { wf: wf.selectedWf, nodeId, stepKey };
  drawGraph(data.spec, data.status);
  renderSteps(data.status);
  loadStepPath();
}

// An agent step's turns live in the agent's session: one turn per attempt, with ids "<instance>/<step>/a<n>".
async function loadStepPath() {
  const p = wf.wfPath, data = wf.wfData;
  if (!p || !data || p.wf !== wf.selectedWf) return;
  const node = data.spec.nodes.find((n) => n.id === p.nodeId);
  if (!node) return;
  const steps = (data.status.steps || []).filter((x) => x.nodeId === p.nodeId);
  const step = p.stepKey ? steps.find((x) => x.stepKey === p.stepKey) : steps[steps.length - 1];
  $('#wf-path-box').hidden = false;
  $('#wf-path-title').textContent = `Agent path: ${node.name || node.id}`;
  if (!step) {
    $('#wf-path-note').textContent = 'This step has not started in this instance.';
    drawPath($('#wf-path'), []);
    return;
  }
  const sessionId = node.session === 'step' ? `${p.wf}/${step.stepKey}` : p.wf;
  let events;
  try {
    events = await api(`api/sessions/${encodeURIComponent(node.agent)}/${encodeURIComponent(sessionId)}/events`);
  } catch (e) { console.warn(e); return; }
  if (wf.wfPath !== p) return;
  const prefix = `${p.wf}/${step.stepKey}/`;
  const r = drawPath($('#wf-path'), events.filter((e) => e.turnId && e.turnId.startsWith(prefix)), { turnWord: 'Attempt' });
  $('#wf-path-note').textContent = `agent ${node.agent} · step ${step.stepKey}` + (r.total > 1 ? ` · ${r.total} attempts` : '');
}

function renderSteps(s) {
  const tb = $('#wf-steps tbody');
  tb.replaceChildren(...(s.steps || []).map((st) => el('tr', st.type === 'agent'
      ? { class: 'clickable' + (wf.wfPath && wf.wfPath.stepKey === st.stepKey ? ' sel' : ''), title: 'Show the path the agent took',
          onclick: () => selectAgentStep(st.nodeId, st.stepKey) }
      : st.type === 'plan' && wf.wfExtra.plans[st.nodeId] && wf.wfExtra.plans[st.nodeId].child
      ? { class: 'clickable', title: 'Open the plan this step runs', onclick: () => selectWorkflow(wf.wfExtra.plans[st.nodeId].child) }
      : {},
    el('td', { class: 'mono', text: st.stepKey }),
    el('td', { class: 'mono', text: st.nodeId }),
    el('td', { text: st.type }),
    el('td', { class: 'mono', text: st.branch }),
    el('td', {}, el('span', { class: 'badge ' + stepBadge(st.status), text: st.status })),
    el('td', { class: 'num', text: st.attempt }),
    el('td', { class: 'mono', text: time(st.startedAt) }),
    el('td', { class: 'mono', text: took(st.startedAt, st.finishedAt) }),
    el('td', { text: [st.message, st.type === 'task' && wf.wfExtra.holders[st.nodeId]
      ? '→ ' + holderText(wf.wfExtra.holders[st.nodeId]) : ''].filter(Boolean).join(' · ') }))));
}
const stepBadge = (status) => ({ FINISHED: 'ok', STARTED: 'run', FAILED: 'bad', RETRYING: 'warn', OUTCOME_UNKNOWN: 'warn' }[status] || '');

// State of each node: from the latest step record, then from the active tokens.
function nodeStates(spec, s) {
  const states = {};
  for (const n of spec.nodes) states[n.id] = 'idle';
  for (const st of s.steps || []) {
    states[st.nodeId] = { FINISHED: 'finished', STARTED: 'running', FAILED: 'failed', RETRYING: 'retrying',
      OUTCOME_UNKNOWN: 'waiting' }[st.status] || states[st.nodeId];
  }
  const waitingTypes = new Set(['human', 'task', 'external', 'timer', 'event', 'subflow', 'plan']);
  const byId = Object.fromEntries(spec.nodes.map((n) => [n.id, n]));
  for (const p of s.active || []) {
    const n = byId[p.nodeId];
    if (!n) continue;
    if (p.state === 'STARTED') states[p.nodeId] = waitingTypes.has(n.type) ? 'waiting' : 'running';
    else if (p.state === 'WAITING_RETRY') states[p.nodeId] = 'retrying';
    else if (p.state === 'OUTCOME_UNKNOWN') states[p.nodeId] = 'waiting';
    else if (p.state === 'READY' && states[p.nodeId] === 'idle') states[p.nodeId] = 'running';
  }
  if (s.status === 'COMPLETED') {
    for (const n of spec.nodes) if (n.type === 'end' && (s.steps || []).length && states[n.id] === 'idle') {
      // The end node reached is the one after the last finished step.
      const last = [...(s.steps || [])].reverse().find((x) => x.status === 'FINISHED');
      if (last && edgesFrom(byId[last.nodeId]).some((e) => e.to === n.id)) states[n.id] = 'finished';
    }
  }
  if (s.status === 'FAILED') {
    for (const n of spec.nodes) if (n.type === 'fail' && (s.active || []).some((p) => p.nodeId === n.id)) states[n.id] = 'failed';
  }
  return states;
}

export function edgesFrom(n) {
  if (!n) return [];
  const out = [];
  if (n.next) out.push({ to: n.next, kind: 'next' });
  for (const b of n.branches || []) out.push({ to: b.next, kind: 'branch', label: b.when });
  if (n.otherwise) out.push({ to: n.otherwise, kind: 'branch', label: 'otherwise' });
  for (const p of n.paths || []) out.push({ to: p, kind: 'next' });
  if (n.onError) out.push({ to: n.onError, kind: 'err', label: 'on error' });
  if (n.compensate) out.push({ to: n.compensate, kind: 'comp', label: 'undo' });
  return out;
}

export function layout(spec) {
  const byId = Object.fromEntries(spec.nodes.map((n) => [n.id, n]));
  // Longest-path layering: a node sits below every node that leads to it, so forward edges
  // always point down. Edges that close a loop (found by a depth-first walk) are ignored here.
  const forward = {};
  const seen = new Set(), onStack = new Set(), post = [];
  const walk = (id) => {
    seen.add(id); onStack.add(id);
    forward[id] = [];
    for (const e of edgesFrom(byId[id])) {
      if (e.kind === 'comp' || !byId[e.to] || onStack.has(e.to)) continue;
      forward[id].push(e.to);
      if (!seen.has(e.to)) walk(e.to);
    }
    onStack.delete(id);
    post.push(id);
  };
  if (byId[spec.start]) walk(spec.start);
  const layer = {};
  const order = post.reverse();
  for (const id of order) layer[id] ??= 0;
  for (const id of order) for (const to of forward[id]) layer[to] = Math.max(layer[to] ?? 0, layer[id] + 1);
  // Nodes reached only as compensation, or not at all, go to a column on the right.
  const extra = spec.nodes.filter((n) => layer[n.id] == null);
  const layers = [];
  // Keep spec order inside a layer, so the picture stays the same from one render to the next.
  for (const n of spec.nodes) if (layer[n.id] != null) (layers[layer[n.id]] ||= []).push(n.id);
  const W = 168, H = 50, GX = 34, GY = 64;
  const widest = Math.max(1, ...layers.map((l) => l.length));
  const width = Math.max(widest * (W + GX) + GX + (extra.length ? W + 3 * GX : 0), 520);
  const mainWidth = widest * (W + GX) + GX;
  const pos = {};
  layers.forEach((ids, i) => {
    const rowW = ids.length * (W + GX) - GX;
    const x0 = (mainWidth - rowW) / 2;
    ids.forEach((id, j) => { pos[id] = { x: x0 + j * (W + GX), y: 24 + i * (H + GY) }; });
  });
  extra.forEach((n, i) => { pos[n.id] = { x: mainWidth + 2 * GX, y: 24 + i * (H + GY) }; });
  const height = 24 + Math.max(layers.length, extra.length) * (H + GY);
  return { pos, W, H, width, height, byId, layer };
}

// An edge that skips a layer runs down beside the nodes it would otherwise cross, then enters
// its target from above.
function sideRoute(a, b, W, H, pos, layer, fromId, toId) {
  const ac = a.x + W / 2, bc = b.x + W / 2;
  const left = bc <= ac;
  const between = Object.keys(pos).filter((id) => layer[id] > layer[fromId] && layer[id] < layer[toId]);
  const xs = [a, b, ...between.map((id) => pos[id])];
  const sideX = left ? Math.min(...xs.map((p) => p.x)) - 16 : Math.max(...xs.map((p) => p.x + W)) + 16;
  const ys = a.y + H / 2, sx = left ? a.x : a.x + W;
  const tx = left ? b.x + W * 0.3 : b.x + W * 0.7;
  return `M${sx},${ys} Q${sideX},${ys} ${sideX},${ys + 22} L${sideX},${b.y - 30} C${sideX},${b.y - 12} ${tx},${b.y - 20} ${tx},${b.y}`;
}

function drawGraph(spec, s) {
  const svg = $('#wf-graph');
  const { pos, W, H, width, height, byId, layer } = layout(spec);
  svg.setAttribute('viewBox', `0 0 ${width} ${height}`);
  svg.setAttribute('width', width);
  svg.setAttribute('height', height);
  svg.replaceChildren();
  const defs = sv('defs');
  for (const [id, color] of [['arrow', '#a8a49b'], ['arrow-taken', '#2e9a5a'], ['arrow-err', '#d0393e'], ['arrow-comp', '#7a4fc7']]) {
    const m = sv('marker', { id, viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 7, markerHeight: 7, orient: 'auto-start-reverse' });
    m.append(sv('path', { d: 'M0,0 L10,5 L0,10 z', fill: color }));
    defs.append(m);
  }
  svg.append(defs);
  const states = nodeStates(spec, s);
  const finishedSteps = (s.steps || []).filter((x) => x.status === 'FINISHED');
  const visited = new Set(finishedSteps.map((x) => x.nodeId));

  const edgeLayer = sv('g');
  const labelLayer = sv('g');
  const nodeBoxes = spec.nodes.filter((n) => pos[n.id]).map((n) => ({ x: pos[n.id].x - 2, y: pos[n.id].y - 2, w: W + 4, h: H + 4 }));
  const labelBoxes = [];
  const overlaps = (p, q) => p.x < q.x + q.w && q.x < p.x + p.w && p.y < q.y + q.h && q.y < p.y + p.h;
  for (const n of spec.nodes) {
    const a = pos[n.id];
    if (!a) continue;
    for (const e of edgesFrom(n)) {
      const b = pos[e.to];
      if (!b) continue;
      const taken = visited.has(n.id) && (states[e.to] !== 'idle') && e.kind !== 'comp' && e.kind !== 'err';
      let d;
      const x1 = a.x + W / 2, y1 = a.y + H, x2 = b.x + W / 2, y2 = b.y;
      if (e.kind === 'comp') {
        d = `M${a.x + W},${a.y + H / 2} C${a.x + W + 60},${a.y + H / 2} ${b.x - 60},${b.y + H / 2} ${b.x},${b.y + H / 2}`;
      } else if (b.y <= a.y) {
        // A loop back up: go round the right side.
        const side = Math.max(a.x, b.x) + W + 26;
        d = `M${a.x + W},${a.y + H / 2} C${side},${a.y + H / 2} ${side},${b.y + H / 2} ${b.x + W},${b.y + H / 2}`;
      } else if ((layer[e.to] ?? 0) - (layer[n.id] ?? 0) > 1) {
        d = sideRoute(a, b, W, H, pos, layer, n.id, e.to);
      } else {
        const my = (y1 + y2) / 2;
        d = `M${x1},${y1} C${x1},${my} ${x2},${my} ${x2},${y2}`;
      }
      const cls = 'g-edge' + (e.kind === 'err' ? ' err' : e.kind === 'comp' ? ' comp' : taken ? ' taken' : '');
      const marker = e.kind === 'err' ? 'arrow-err' : e.kind === 'comp' ? 'arrow-comp' : taken ? 'arrow-taken' : 'arrow';
      const path = sv('path', { d, class: cls, 'marker-end': `url(#${marker})` });
      edgeLayer.append(path);
      if (!edgeLayer.isConnected) svg.append(edgeLayer);
      if (e.label) {
        const text = e.label.length > 26 ? e.label.slice(0, 25) + '…' : e.label;
        // Labels sit along their own edge, at the first spot that clears every node and every
        // label already placed. Without a free spot they fall back to the first candidate.
        const lw = text.length * 6.4 + 6, lh = 13;
        let lx = (x1 + x2) / 2, ly = (y1 + y2) / 2;
        try {
          const len = path.getTotalLength();
          const tries = e.kind === 'comp' ? [0.5, 0.35, 0.65] : [0.62, 0.5, 0.75, 0.4, 0.85, 0.3];
          let best = null;
          for (const f of tries) {
            const pt = path.getPointAtLength(len * f);
            const box = { x: pt.x - lw / 2, y: pt.y - lh / 2, w: lw, h: lh };
            best ||= box;
            if (!nodeBoxes.some((r) => overlaps(box, r)) && !labelBoxes.some((r) => overlaps(box, r))) { best = box; break; }
          }
          labelBoxes.push(best);
          lx = best.x + lw / 2; ly = best.y + lh / 2 + 3.5;
        } catch (err) { /* not rendered yet */ }
        const t = sv('text', { x: lx, y: ly, class: 'g-label' + (e.kind === 'comp' ? ' comp' : ''), 'text-anchor': 'middle' });
        t.textContent = text;
        const title = sv('title');
        title.textContent = e.label;
        t.append(title);
        labelLayer.append(t);
      }
    }
  }
  svg.append(edgeLayer);
  const nodeLayer = sv('g');
  for (const n of spec.nodes) {
    const p = pos[n.id];
    if (!p) continue;
    const agentStep = n.type === 'agent';
    const plan = n.type === 'plan' ? wf.wfExtra.plans[n.id] : null;
    const picked = agentStep && wf.wfPath && wf.wfPath.nodeId === n.id;
    const clickable = agentStep || (plan && plan.child);
    const g = sv('g', { class: `g-node ${states[n.id]}${clickable ? ' clickable' : ''}${picked ? ' selected' : ''}`,
      transform: `translate(${p.x},${p.y})`, 'data-node': n.id });
    if (agentStep) g.addEventListener('click', () => selectAgentStep(n.id, null));
    if (plan && plan.child) g.addEventListener('click', () => selectWorkflow(plan.child));
    g.append(sv('rect', { width: W, height: H, rx: 9 }));
    const t = sv('text', { x: 10, y: 15, class: 't' });
    t.textContent = n.type + (detailOf(n) ? ' · ' + detailOf(n) : '');
    const name = sv('text', { x: 10, y: 33 });
    name.textContent = trim(n.name || n.id, 21);
    const holder = n.type === 'task' ? wf.wfExtra.holders[n.id] : null;
    if (holder) name.textContent = trim('→ ' + holderText(holder), 24);
    if (plan) name.textContent = plan.waiting ? `plan v${plan.version}: awaiting approval` : `plan v${plan.version} · open ▸`;
    const id = sv('text', { x: W - 8, y: 15, class: 'n', 'text-anchor': 'end' });
    const attempts = (s.steps || []).filter((x) => x.nodeId === n.id).reduce((m, x) => Math.max(m, x.attempt || 0), 0);
    id.textContent = attempts > 1 ? `try ${attempts}` : '';
    const title = sv('title');
    title.textContent = `${n.id} (${n.type}) — ${states[n.id]}`;
    g.append(t, name, id, title);
    nodeLayer.append(g);
  }
  svg.append(nodeLayer, labelLayer);
  // Labels sit on a light background so edges do not cross them.
  for (const t of labelLayer.querySelectorAll('text')) {
    try {
      const bb = t.getBBox();
      const r = sv('rect', { x: bb.x - 3, y: bb.y - 1, width: bb.width + 6, height: bb.height + 2, rx: 3, class: 'g-label-bg' });
      labelLayer.insertBefore(r, t);
    } catch (e) { /* not rendered yet */ }
  }
}
function detailOf(n) {
  return trim(n.agent || n.tool || (n.assignTo && n.assignTo.capability) || n.role || n.system || n.event || n.workflow
    || n.duration || '', 14);
}
function ping(nodeId) {
  const g = document.querySelector(`#wf-graph g[data-node="${CSS.escape(nodeId)}"]`);
  if (!g) return;
  g.classList.remove('ping');
  void g.getBBox();
  g.classList.add('ping');
}
