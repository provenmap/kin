// Durable Agents dev viewer. Plain JavaScript and SVG, no build step.
(() => {
  'use strict';

  const $ = (sel, root = document) => root.querySelector(sel);
  const el = (tag, attrs = {}, ...kids) => {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs)) {
      if (v == null) continue;
      if (k === 'class') n.className = v;
      else if (k === 'text') n.textContent = v;
      else if (k.startsWith('on')) n.addEventListener(k.slice(2), v);
      else n.setAttribute(k, v);
    }
    for (const kid of kids) if (kid != null) n.append(kid);
    return n;
  };
  const SVG = 'http://www.w3.org/2000/svg';
  const sv = (tag, attrs = {}) => {
    const n = document.createElementNS(SVG, tag);
    for (const [k, v] of Object.entries(attrs)) if (v != null) n.setAttribute(k, v);
    return n;
  };
  const api = async (path, opts) => {
    const r = await fetch(path, opts);
    if (!r.ok) throw new Error(`${r.status} ${await r.text()}`);
    return r.json();
  };
  const shortNode = (addr) => {
    if (!addr) return '?';
    const m = /@([^:]+):(\d+)/.exec(addr);
    return m ? `${m[1]}:${m[2]}` : addr;
  };
  const time = (iso) => {
    if (!iso) return '';
    const d = new Date(iso);
    return d.toLocaleTimeString([], { hour12: false }) + '.' + String(d.getMilliseconds()).padStart(3, '0');
  };
  const took = (a, b) => {
    if (!a || !b) return '';
    const ms = new Date(b) - new Date(a);
    return ms < 1000 ? `${ms} ms` : ms < 60000 ? `${(ms / 1000).toFixed(1)} s` : `${Math.round(ms / 60000)} min`;
  };
  const money = (v) => (v == null || v === '' ? '' : Number(v) === 0 ? '0' : Number(v).toFixed(5));
  const debounce = (fn, ms) => {
    let t;
    return (...a) => { clearTimeout(t); t = setTimeout(() => fn(...a), ms); };
  };

  const state = {
    tab: 'workflows',
    info: null,
    workflows: new Map(),   // instanceId -> {id, name, lastKind, at, node, active}
    sessions: new Map(),    // entityId "type|id" -> {...}
    selectedWf: null,
    selectedSession: null,
    selectedReport: null,
    wfData: null,
    cluster: null,
    entityNode: new Map(),  // "workflow/id" -> node address
    recentArrivals: new Set(),
    allTurns: false,        // Sessions tab: draw every turn of the path, not only the last three
    wfPath: null,           // {wf, nodeId, stepKey}: the agent step whose path shows under the workflow graph
    wfExtra: { holders: {}, plans: {} }, // from the workflow's events: who holds each task node, the plan each plan node runs
  };

  // ---------------------------------------------------------------- tabs
  for (const b of document.querySelectorAll('.tabs button')) {
    b.addEventListener('click', () => showTab(b.dataset.tab));
  }
  function showTab(name) {
    state.tab = name;
    for (const b of document.querySelectorAll('.tabs button')) b.classList.toggle('active', b.dataset.tab === name);
    for (const s of document.querySelectorAll('.tab')) s.classList.toggle('active', s.id === `tab-${name}`);
    if (name === 'cluster') loadCluster();
    if (name === 'replay') { loadReplays(); fillTargets(); }
    if (name === 'sessions') loadSessions();
    if (name === 'workflows') loadWorkflows();
    if (name === 'participants') loadParticipants();
    location.hash = name;
  }

  // ---------------------------------------------------------------- activity log + live feed
  const logEl = $('#log');
  $('#log-toggle').addEventListener('click', (e) => {
    logEl.classList.toggle('collapsed');
    e.target.textContent = logEl.classList.contains('collapsed') ? 'show' : 'hide';
  });

  $('#s-path-all').addEventListener('click', () => {
    state.allTurns = !state.allTurns;
    if (state.selectedSession) loadTimeline(state.selectedSession);
  });
  $('#wf-path-close').addEventListener('click', () => {
    state.wfPath = null;
    $('#wf-path-box').hidden = true;
    if (state.wfData && state.wfData.spec) drawGraph(state.wfData.spec, state.wfData.status);
  });

  function summary(a) {
    const d = a.data || {};
    const bits = [];
    for (const k of ['nodeId', 'model', 'tool', 'attempt', 'next', 'status', 'decision', 'failureKind', 'kind', 'version']) {
      if (d[k] != null && d[k] !== '') bits.push(`${k}=${d[k]}`);
    }
    if (d.inputTokens != null) bits.push(`tokens=${d.inputTokens}/${d.outputTokens}`);
    if (d.cost != null) bits.push(`cost=${money(d.cost)}`);
    return bits.join(' ');
  }
  function logLine(a) {
    const bad = /Fail|Unknown|Exceeded|Rejected|Stopped/.test(a.kind);
    const wait = /Approval|Escalated|Paused/.test(a.kind);
    const li = el('li', {},
      el('span', { class: 't', text: time(a.at) + ' ' }),
      el('span', { class: 'n', text: shortNode(a.node) + ' ' }),
      el('span', { class: 'e', text: `${a.entityType}/${a.entityId} ` }),
      el('span', { class: 'k' + (bad ? ' bad' : wait ? ' wait' : ''), text: a.kind + ' ' }),
      el('span', { text: summary(a) }));
    const atBottom = logEl.scrollTop + logEl.clientHeight >= logEl.scrollHeight - 4;
    logEl.append(li);
    while (logEl.children.length > 400) logEl.firstChild.remove();
    if (atBottom) logEl.scrollTop = logEl.scrollHeight;
  }

  function noteEntity(a) {
    const key = `${a.entityType}/${a.entityId}`;
    const prev = state.entityNode.get(key);
    if (a.kind !== 'EntityStopped') {
      if (prev && prev !== a.node) {
        state.recentArrivals.add(key);
        setTimeout(() => state.recentArrivals.delete(key), 4000);
      }
      state.entityNode.set(key, a.node);
    }
    const map = a.entityType === 'workflow' ? state.workflows : a.entityType === 'session' ? state.sessions : null;
    if (!map) return;
    const old = map.get(a.entityId) || { id: a.entityId };
    const name = (a.data && (a.data.workflowId || a.data.agentType)) || old.name;
    map.set(a.entityId, { ...old, name, lastKind: a.kind, at: a.at, node: a.kind === 'EntityStopped' ? old.node : a.node,
      active: a.kind !== 'EntityStopped' });
  }

  const refreshWf = debounce(() => state.selectedWf && loadWorkflow(state.selectedWf, true), 120);
  const refreshSession = debounce(() => state.selectedSession && loadTimeline(state.selectedSession), 250);
  const refreshCluster = debounce(() => state.tab === 'cluster' && loadCluster(), 300);
  const refreshLists = debounce(() => {
    if (state.tab === 'workflows') renderWfList();
    if (state.tab === 'sessions') renderSessionList();
  }, 200);

  function onActivity(a) {
    logLine(a);
    noteEntity(a);
    refreshLists();
    if (a.entityType === 'workflow' && a.entityId === state.selectedWf) {
      refreshWf();
      if (a.data && a.data.nodeId) ping(a.data.nodeId);
    }
    if (a.entityType === 'session' && a.entityId === state.selectedSession) refreshSession();
    if (state.tab === 'participants' && ['robot', 'participant', 'inbox', 'trigger'].includes(a.entityType)) refreshParticipants();
    if (a.kind === 'EntityStarted' || a.kind === 'EntityStopped') refreshCluster();
    else if (state.tab === 'cluster') renderCluster();
  }

  function connect() {
    const live = $('#live');
    const es = new EventSource('api/stream');
    es.onopen = () => { live.className = 'live on'; live.title = 'Live feed connected'; };
    es.onerror = () => { live.className = 'live off'; live.title = 'Live feed disconnected; retrying'; };
    es.onmessage = (m) => {
      if (!m.data) return;
      try { onActivity(JSON.parse(m.data)); } catch (e) { console.warn(e); }
    };
  }

  // ---------------------------------------------------------------- workflows
  async function loadWorkflows() {
    try {
      const list = await api('api/workflows');
      for (const w of list) {
        const old = state.workflows.get(w.entityId) || {};
        state.workflows.set(w.entityId, { id: w.entityId, name: w.name || old.name, lastKind: w.lastKind || old.lastKind,
          at: w.at || old.at, node: w.node || old.node, active: w.active });
      }
    } catch (e) { console.warn(e); }
    renderWfList();
  }

  function sortedEntities(map) {
    return [...map.values()].sort((a, b) => (b.at || '').localeCompare(a.at || '') || a.id.localeCompare(b.id));
  }

  function renderWfList() {
    const ul = $('#wf-list');
    const items = sortedEntities(state.workflows);
    $('#wf-count').textContent = items.length ? `(${items.length})` : '';
    ul.replaceChildren(...items.map((w) => {
      const li = el('li', { class: w.id === state.selectedWf ? 'sel' : '', onclick: () => selectWorkflow(w.id) },
        el('span', { class: 'id', text: w.id }),
        el('span', { class: 'dim', text: w.at ? time(w.at) : '' }),
        el('span', { class: 'what', text: [w.name, w.lastKind].filter(Boolean).join(' · ') }));
      return li;
    }));
  }

  function selectWorkflow(id) {
    state.selectedWf = id;
    renderWfList();
    loadWorkflow(id);
  }

  async function loadWorkflow(id, live) {
    let data;
    try { data = await api(`api/workflows/${encodeURIComponent(id)}`); } catch (e) { console.warn(e); return; }
    if (state.selectedWf !== id) return;
    state.wfData = data;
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
    if (state.selectedWf !== id) return;
    const fail = $('#wf-failure');
    fail.hidden = !s.failure;
    fail.textContent = s.failure ? `${s.failureKind}: ${s.failure}` : '';
    if (data.spec) drawGraph(data.spec, s);
    renderSteps(s);
    if (state.wfPath && state.wfPath.wf === id) loadStepPath();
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
    state.wfExtra = extra;
  }
  function holderText(h) {
    if (!h) return '';
    return h.startsWith('role|') ? `in ${h.slice(5)} inbox` : h;
  }

  function selectAgentStep(nodeId, stepKey) {
    const data = state.wfData;
    if (!data || !data.spec) return;
    state.wfPath = { wf: state.selectedWf, nodeId, stepKey };
    drawGraph(data.spec, data.status);
    renderSteps(data.status);
    loadStepPath();
  }

  // An agent step's turns live in the agent's session: one turn per attempt, with ids "<instance>/<step>/a<n>".
  async function loadStepPath() {
    const p = state.wfPath, data = state.wfData;
    if (!p || !data || p.wf !== state.selectedWf) return;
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
    if (state.wfPath !== p) return;
    const prefix = `${p.wf}/${step.stepKey}/`;
    const r = drawPath($('#wf-path'), events.filter((e) => e.turnId && e.turnId.startsWith(prefix)), { turnWord: 'Attempt' });
    $('#wf-path-note').textContent = `agent ${node.agent} · step ${step.stepKey}` + (r.total > 1 ? ` · ${r.total} attempts` : '');
  }

  function renderSteps(s) {
    const tb = $('#wf-steps tbody');
    tb.replaceChildren(...(s.steps || []).map((st) => el('tr', st.type === 'agent'
        ? { class: 'clickable' + (state.wfPath && state.wfPath.stepKey === st.stepKey ? ' sel' : ''), title: 'Show the path the agent took',
            onclick: () => selectAgentStep(st.nodeId, st.stepKey) }
        : st.type === 'plan' && state.wfExtra.plans[st.nodeId] && state.wfExtra.plans[st.nodeId].child
        ? { class: 'clickable', title: 'Open the plan this step runs', onclick: () => selectWorkflow(state.wfExtra.plans[st.nodeId].child) }
        : {},
      el('td', { class: 'mono', text: st.stepKey }),
      el('td', { class: 'mono', text: st.nodeId }),
      el('td', { text: st.type }),
      el('td', { class: 'mono', text: st.branch }),
      el('td', {}, el('span', { class: 'badge ' + stepBadge(st.status), text: st.status })),
      el('td', { class: 'num', text: st.attempt }),
      el('td', { class: 'mono', text: time(st.startedAt) }),
      el('td', { class: 'mono', text: took(st.startedAt, st.finishedAt) }),
      el('td', { text: [st.message, st.type === 'task' && state.wfExtra.holders[st.nodeId]
        ? '→ ' + holderText(state.wfExtra.holders[st.nodeId]) : ''].filter(Boolean).join(' · ') }))));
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

  function edgesFrom(n) {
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

  function layout(spec) {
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
      const plan = n.type === 'plan' ? state.wfExtra.plans[n.id] : null;
      const picked = agentStep && state.wfPath && state.wfPath.nodeId === n.id;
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
      const holder = n.type === 'task' ? state.wfExtra.holders[n.id] : null;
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
  const trim = (s, n) => (s.length > n ? s.slice(0, n - 1) + '…' : s);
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

  // ---------------------------------------------------------------- cluster
  async function loadCluster() {
    try { state.cluster = await api('api/cluster'); } catch (e) { console.warn(e); return; }
    for (const ent of state.cluster.entities || []) {
      if (ent.node && ent.active) state.entityNode.set(`${ent.entityType}/${ent.entityId}`, ent.node);
      if (!ent.active) state.entityNode.delete(`${ent.entityType}/${ent.entityId}`);
    }
    renderCluster();
  }

  function renderCluster() {
    const c = state.cluster;
    if (!c) return;
    const wrap = $('#nodes');
    const unreachable = new Set(c.unreachable || []);
    const byNode = new Map();
    for (const m of c.members) byNode.set(m.address, { wf: [], s: [] });
    for (const [key, node] of state.entityNode) {
      const [type, ...rest] = key.split('/');
      const id = rest.join('/');
      const map = type === 'workflow' ? state.workflows : state.sessions;
      const ent = map.get(id);
      if (ent && ent.active === false) continue;
      if (!byNode.has(node)) continue;
      byNode.get(node)[type === 'workflow' ? 'wf' : 's'].push({ id, key });
    }
    wrap.replaceChildren(...c.members.map((m) => {
      const self = m.address === c.self;
      const down = unreachable.has(m.address) || m.status !== 'Up';
      const held = byNode.get(m.address) || { wf: [], s: [] };
      const chips = (list, cls, onclick) => el('div', { class: 'chips' }, ...list.sort((a, b) => a.id.localeCompare(b.id)).slice(0, 80).map((x) =>
        el('span', { class: `chip ${cls}${state.recentArrivals.has(x.key) ? ' new' : ''}`, title: x.id, text: x.id, onclick: () => onclick(x.id) })));
      const card = el('div', { class: `node-card${self ? ' self' : ''}${down ? ' down' : ''}` },
        el('h4', {}, shortNode(m.address),
          el('span', { class: 'badge ' + (down ? 'bad' : 'ok'), text: unreachable.has(m.address) ? 'unreachable' : m.status }),
          self ? el('span', { class: 'badge', text: 'viewer' }) : null),
        el('div', { class: 'roles', text: (m.roles || []).length ? `roles: ${m.roles.join(', ')}` : 'no roles' }),
        el('div', { class: 'counts' },
          el('span', {}, el('b', { text: (c.workflowCounts || {})[m.address] ?? held.wf.length }), 'workflow instances'),
          el('span', {}, el('b', { text: (c.sessionCounts || {})[m.address] ?? held.s.length }), 'agent sessions')),
        el('div', { class: 'group-title', text: 'Workflow instances seen here' }),
        chips(held.wf, 'wf', (id) => { showTab('workflows'); selectWorkflow(id); }),
        el('div', { class: 'group-title', text: 'Sessions seen here' }),
        chips(held.s, 's', (id) => { showTab('sessions'); selectSession(id); }),
        c.demoMode && !self && !down ? el('button', { class: 'stop', text: 'Stop node', onclick: () => stopNode(m.address) }) : null);
      return card;
    }));
  }

  async function stopNode(address) {
    if (!confirm(`Stop ${shortNode(address)}? Its JVM halts at once, like a crash. Its sessions and workflow instances move to the other nodes.`)) return;
    const r = await fetch('api/demo/stop-node', { method: 'POST', body: JSON.stringify({ address }) });
    if (!r.ok) alert(await r.text());
    setTimeout(loadCluster, 800);
  }

  // ---------------------------------------------------------------- sessions
  async function loadSessions() {
    try {
      const list = await api('api/sessions');
      for (const x of list) {
        const old = state.sessions.get(x.entityId) || {};
        state.sessions.set(x.entityId, { id: x.entityId, name: x.name || old.name, lastKind: x.lastKind || old.lastKind,
          at: x.at || old.at, node: x.node || old.node, active: x.active });
      }
    } catch (e) { console.warn(e); }
    renderSessionList();
  }

  function renderSessionList() {
    const ul = $('#s-list');
    const items = sortedEntities(state.sessions);
    $('#s-count').textContent = items.length ? `(${items.length})` : '';
    ul.replaceChildren(...items.map((x) => {
      const [type, sid] = splitSession(x.id);
      return el('li', { class: x.id === state.selectedSession ? 'sel' : '', title: x.id, onclick: () => selectSession(x.id) },
        el('span', { class: 'id', text: sid }),
        el('span', { class: 'dim', text: x.at ? time(x.at) : '' }),
        el('span', { class: 'what', text: [type, x.lastKind].filter(Boolean).join(' · ') }));
    }));
  }

  function selectSession(id) {
    state.selectedSession = id;
    renderSessionList();
    loadTimeline(id);
  }

  function splitSession(id) {
    const i = id.indexOf('|');
    return [id.slice(0, i), id.slice(i + 1)];
  }

  async function loadTimeline(id) {
    const [type, sid] = splitSession(id);
    let events;
    try { events = await api(`api/sessions/${encodeURIComponent(type)}/${encodeURIComponent(sid)}/events`); } catch (e) { console.warn(e); return; }
    if (state.selectedSession !== id) return;
    $('#s-empty').hidden = true;
    $('#s-detail').hidden = false;
    $('#s-title').textContent = `${type} / ${sid}`;
    let tin = 0, tout = 0, cost = 0, calls = 0;
    const rows = events.map((e, i) => {
      const cls = /^ModelCall/.test(e.type) || e.type === 'HistorySummarised' ? 'ev-model'
        : /^Tool/.test(e.type) ? (e.type === 'ToolOutcomeUnknown' || e.type === 'ToolCallFailed' ? 'ev-bad' : 'ev-tool')
        : /^Approval|Paused|Resumed/.test(e.type) ? 'ev-human'
        : /Failed|Exceeded|Rejected/.test(e.type) ? 'ev-bad'
        : e.type === 'TurnCompleted' ? 'ev-done' : '';
      if (e.type === 'ModelCallFinished' || e.type === 'HistorySummarised') {
        tin += e.inputTokens || 0; tout += e.outputTokens || 0; cost += Number(e.cost || 0); calls++;
      }
      const showTokens = e.type === 'ModelCallFinished' || e.type === 'HistorySummarised';
      return el('tr', { class: cls },
        el('td', { class: 'num dim', text: i + 1 }),
        el('td', { class: 'mono', text: time(e.at) }),
        el('td', { text: e.type }),
        el('td', { class: 'mono dim', text: e.turnId ? trim(e.turnId, 14) : '' }),
        el('td', { text: eventDetail(e) }),
        el('td', { class: 'num', text: showTokens ? e.inputTokens : '' }),
        el('td', { class: 'num', text: showTokens ? e.outputTokens : '' }),
        el('td', { class: 'num mono', text: showTokens ? money(e.cost) : '' }));
    });
    $('#s-events tbody').replaceChildren(...rows);
    $('#s-totals').textContent = `${events.length} events · ${calls} model calls · ${tin} in / ${tout} out tokens · cost ${money(cost)}`;
    drawBars(events.filter((e) => e.type === 'ModelCallFinished' || e.type === 'HistorySummarised'));
    const shown = drawPath($('#s-path'), events, { maxTurns: state.allTurns ? 0 : 3 });
    const more = $('#s-path-all');
    more.hidden = shown.total <= 3;
    more.textContent = state.allTurns ? 'show the last 3 turns' : `show all ${shown.total} turns`;
  }

  function eventDetail(e) {
    switch (e.type) {
      case 'TurnStarted': return `agent v${e.agentVersion}, prompt ${e.promptId} v${e.promptVersion}, model ${e.model}`;
      case 'ModelCallStarted': return `${e.model}, attempt ${e.attempt}`;
      case 'ModelCallFinished': return `${e.model}` + ((e.toolCalls || []).length ? ` → ${(e.toolCalls || []).map((t) => t.tool).join(', ')}` : ' → answer');
      case 'ModelCallFailed': return `${e.errorKind}: ${e.message}` + (e.willRetry ? ' (will retry)' : '') + (e.switchToFallback ? ` → ${e.fallbackModel}` : '');
      case 'ToolCallStarted': return `${e.tool}, attempt ${(e.attempt || 0) + 1}` + (e.idempotent ? ', idempotent' : '');
      case 'ToolCallFinished': return `${e.tool}` + (e.isError ? ' (error result)' : '');
      case 'ToolCallFailed': return `${e.tool}: ${e.kind} ${e.message || ''}`;
      case 'ToolOutcomeUnknown': return `${e.tool}: ${e.reason} → task for a person`;
      case 'ToolOutcomeResolved': return `${e.decision} by ${e.decidedBy}`;
      case 'ApprovalRequested': return `${e.tool}, ${e.mode}, role ${e.role}`;
      case 'ApprovalDecided': return `${e.decision} by ${e.decidedBy}` + (e.note ? `: ${e.note}` : '');
      case 'ApprovalEscalated': return `to ${e.role}`;
      case 'OutputRejected': return e.reason;
      case 'BudgetExceeded': return `${e.scope}: ${e.message}`;
      case 'TurnCompleted': return `model ${e.model}, agent v${e.agentVersion}`;
      case 'TurnFailed': return `${e.failureKind}: ${e.message}`;
      case 'HistorySummarised': return `${e.replacedItems} items summarised by ${e.model}`;
      case 'SessionPaused': return `by ${e.by}` + (e.reason ? `: ${e.reason}` : '');
      case 'SessionResumed': return `by ${e.by}`;
      default: return '';
    }
  }

  function drawBars(calls) {
    const svg = $('#s-bars');
    const w = svg.clientWidth || 800, h = 90, pad = 22;
    svg.setAttribute('viewBox', `0 0 ${w} ${h}`);
    svg.replaceChildren();
    if (!calls.length) {
      const t = sv('text', { x: 12, y: 50 });
      t.textContent = 'No model calls yet';
      svg.append(t);
      return;
    }
    const max = Math.max(...calls.map((c) => (c.inputTokens || 0) + (c.outputTokens || 0)), 1);
    const bw = Math.min(28, (w - 2 * pad) / calls.length - 4);
    calls.forEach((c, i) => {
      const x = pad + i * (bw + 4);
      const hin = ((c.inputTokens || 0) / max) * (h - 30);
      const hout = ((c.outputTokens || 0) / max) * (h - 30);
      const r1 = sv('rect', { x, y: h - 16 - hin - hout, width: bw, height: hout, class: 'out', rx: 2 });
      const r2 = sv('rect', { x, y: h - 16 - hin, width: bw, height: hin, class: 'in', rx: 2 });
      const title = sv('title');
      title.textContent = `${c.model}: ${c.inputTokens} in, ${c.outputTokens} out, cost ${money(c.cost)}`;
      r1.append(title.cloneNode(true));
      r2.append(title);
      svg.append(r1, r2);
    });
    const lab = sv('text', { x: pad, y: h - 3 });
    lab.textContent = `tokens per model call (dark: output, light: input) · largest ${max}`;
    svg.append(lab);
  }

  // ---------------------------------------------------------------- agent path
  // The path an agent actually took, built from its session's events: each model call, the tools it chose
  // there, approvals, retries, and how the turn ended. No two sessions need have the same path.

  function buildPath(events) {
    const turns = [];
    const byTurn = new Map();
    const byCall = new Map();
    const byTool = new Map();
    const turnOf = (e) => {
      let t = byTurn.get(e.turnId);
      if (!t) {
        t = { turnId: e.turnId, items: [], end: null, model: null };
        byTurn.set(e.turnId, t);
        turns.push(t);
      }
      return t;
    };
    const note = (t, kind, label, st, detail) => t.items.push({ kind, label, state: st, detail });
    for (const e of events) {
      if (!e.turnId) continue;
      const t = turnOf(e);
      switch (e.type) {
        case 'TurnStarted': t.model = e.model; t.agentVersion = e.agentVersion; break;
        case 'ModelCallStarted': {
          let m = byCall.get(e.callId);
          if (!m) {
            m = { kind: 'model', callId: e.callId, model: e.model, attempts: e.attempt || 1, state: 'running', tools: [] };
            byCall.set(e.callId, m);
            t.items.push(m);
          } else {
            m.attempts = e.attempt || m.attempts + 1;
            m.state = 'running';
            m.model = e.model;
          }
          break;
        }
        case 'ModelCallFailed': {
          const m = byCall.get(e.callId);
          if (!m) break;
          m.state = e.willRetry || e.switchToFallback ? 'retrying' : 'failed';
          m.detail = e.switchToFallback ? `${e.errorKind} → ${e.fallbackModel}` : e.errorKind;
          break;
        }
        case 'ModelCallFinished': {
          const m = byCall.get(e.callId);
          if (!m) break;
          m.state = 'finished';
          m.model = e.model;
          m.tokens = (e.inputTokens || 0) + (e.outputTokens || 0);
          m.cost = e.cost;
          m.tools = (e.toolCalls || []).map((c) => {
            const tool = { kind: 'tool', toolCallId: c.toolCallId, tool: c.tool, state: 'idle', approval: null, attempts: 0 };
            byTool.set(c.toolCallId, tool);
            return tool;
          });
          break;
        }
        case 'ApprovalRequested': {
          const tool = byTool.get(e.toolCallId);
          if (tool) tool.approval = { role: e.role, mode: e.mode, state: 'waiting' };
          break;
        }
        case 'ApprovalEscalated': {
          const tool = byTool.get(e.toolCallId);
          if (tool && tool.approval) { tool.approval.role = e.role; tool.approval.escalated = true; }
          break;
        }
        case 'ApprovalDecided': {
          const tool = byTool.get(e.toolCallId);
          if (!tool || !tool.approval) break;
          const a = tool.approval;
          a.decision = e.decision;
          a.by = e.decidedBy;
          a.state = e.decision === 'REJECT' ? 'failed' : 'finished';
          if (e.decision === 'REJECT') { tool.state = 'skipped'; tool.detail = 'not run: rejected'; }
          if (e.decision === 'PERFORMED') { tool.state = 'finished'; tool.detail = 'done by a person'; }
          break;
        }
        case 'ToolCallStarted': {
          const tool = byTool.get(e.toolCallId);
          if (tool) { tool.state = 'running'; tool.attempts = (e.attempt || 0) + 1; }
          break;
        }
        case 'ToolCallFinished': {
          const tool = byTool.get(e.toolCallId);
          if (tool) { tool.state = e.isError ? 'retrying' : 'finished'; tool.detail = e.isError ? 'error, sent back to the model' : null; }
          break;
        }
        case 'ToolCallFailed': {
          const tool = byTool.get(e.toolCallId);
          if (tool) { tool.state = e.willRetry ? 'retrying' : 'failed'; tool.detail = e.kind; }
          break;
        }
        case 'ToolOutcomeUnknown': {
          const tool = byTool.get(e.toolCallId);
          if (tool) { tool.state = 'waiting'; tool.detail = 'outcome unknown: asked a person'; }
          break;
        }
        case 'ToolOutcomeResolved': {
          const tool = byTool.get(e.toolCallId);
          if (tool) {
            tool.state = { MARK_DONE: 'finished', RETRY: 'running', FAIL: 'failed' }[e.decision] || 'finished';
            tool.detail = `${e.decision.toLowerCase().replace('_', ' ')} by ${e.decidedBy}`;
          }
          break;
        }
        case 'OutputRejected': note(t, 'check', 'Output rejected', 'retrying', e.reason); break;
        case 'HistorySummarised': note(t, 'memory', 'History summarised', 'finished', `${e.replacedItems} items`); break;
        case 'BudgetExceeded': note(t, 'budget', `${e.scope.toLowerCase()} budget`, 'failed', 'stopped'); break;
        case 'SessionPaused': note(t, 'control', 'Paused', 'waiting', e.by); break;
        case 'SessionResumed': note(t, 'control', 'Resumed', 'finished', e.by); break;
        case 'TurnCompleted': t.end = { kind: 'answer', label: 'Answered', state: 'finished', detail: `${e.inputTokens + e.outputTokens} tokens` }; break;
        case 'TurnFailed': t.end = { kind: 'failed', label: e.failureKind, state: 'failed', detail: trim(e.message || '', 24) }; break;
        default: break;
      }
    }
    return turns;
  }

  // Rows of columns: a model call is one row; the tools it chose are the next row, one column each, with an
  // approval above a tool that needed one. Every node in a row links to every node in the next.
  function pathRows(turns, word) {
    const rows = [];
    turns.forEach((t, i) => {
      rows.push({ turn: i, cols: [[{ kind: 'turn', label: `${word} ${t.turnNo}`, state: 'finished', detail: t.model ? `model ${t.model}` : '' }]] });
      for (const it of t.items) {
        if (it.kind === 'model') {
          const chose = it.state !== 'finished' ? '' : it.tools.length ? `chose ${it.tools.length} tool${it.tools.length > 1 ? 's' : ''}` : 'chose to answer';
          rows.push({ turn: i, cols: [[{ kind: 'model', label: it.model || 'model', state: it.state, detail: it.detail || chose, attempts: it.attempts }]] });
          if (it.tools.length) {
            rows.push({ turn: i, cols: it.tools.map((tool) => {
              const col = [];
              if (tool.approval) {
                const a = tool.approval;
                const what = a.mode === 'PROPOSE_ONLY' ? 'proposal' : 'approval';
                col.push({ kind: what, label: a.role || 'a person', state: a.state,
                  detail: a.decision ? `${a.decision.toLowerCase()} by ${a.by}` : a.escalated ? 'escalated, waiting' : 'waiting' });
              }
              col.push({ kind: 'tool', label: tool.tool, state: tool.state, detail: tool.detail, attempts: tool.attempts });
              return col;
            }) });
          }
        } else {
          rows.push({ turn: i, cols: [[it]] });
        }
      }
      if (t.end) rows.push({ turn: i, cols: [[t.end]] });
    });
    return rows;
  }

  function drawPath(svg, events, opts = {}) {
    let turns = buildPath(events);
    turns.forEach((t, i) => { t.turnNo = i + 1; });
    const total = turns.length;
    if (opts.maxTurns && turns.length > opts.maxTurns) turns = turns.slice(-opts.maxTurns);
    const rows = pathRows(turns, opts.turnWord || 'Turn');
    const W = 176, H = 48, GX = 20, GY = 30, TOP = 16, LEFT = 0;
    const colsWide = Math.max(1, ...rows.map((r) => r.cols.length));
    const width = LEFT + colsWide * (W + GX) + GX;
    // A row is as tall as its tallest column (an approval sits above its tool).
    let y = TOP;
    const placed = rows.map((r) => {
      const depth = Math.max(...r.cols.map((c) => c.length));
      const rowW = r.cols.length * (W + GX) - GX;
      const x0 = LEFT + (colsWide * (W + GX) - GX - rowW) / 2 + GX;
      const cols = r.cols.map((c, j) => c.map((n, k) => ({ n, x: x0 + j * (W + GX), y: y + (depth - c.length + k) * (H + GY) })));
      const out = { r, cols, y };
      y += depth * (H + GY);
      return out;
    });
    const height = Math.max(y - GY + TOP, 60);
    svg.setAttribute('viewBox', `0 0 ${width} ${height}`);
    svg.setAttribute('width', width);
    svg.setAttribute('height', height);
    svg.replaceChildren();
    if (!rows.length) {
      const t = sv('text', { x: 12, y: 36, class: 'p-turn' });
      t.textContent = 'No turns yet';
      svg.append(t);
      return { total, shown: 0 };
    }
    const defs = sv('defs');
    for (const [id, color] of [['p-arrow', '#a8a49b'], ['p-arrow-taken', '#2e9a5a']]) {
      const m = sv('marker', { id, viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 7, markerHeight: 7, orient: 'auto-start-reverse' });
      m.append(sv('path', { d: 'M0,0 L10,5 L0,10 z', fill: color }));
      defs.append(m);
    }
    svg.append(defs);
    const edges = sv('g');
    const nodes = sv('g');
    const reached = (n) => n.state && n.state !== 'idle' && n.state !== 'skipped';
    const link = (a, b) => {
      const x1 = a.x + W / 2, y1 = a.y + H, x2 = b.x + W / 2, y2 = b.y, my = (y1 + y2) / 2;
      const taken = reached(b.n);
      edges.append(sv('path', { d: `M${x1},${y1} C${x1},${my} ${x2},${my} ${x2},${y2}`, class: 'g-edge' + (taken ? ' taken' : ''),
        'marker-end': `url(#${taken ? 'p-arrow-taken' : 'p-arrow'})` }));
    };
    placed.forEach((p, i) => {
      for (const c of p.cols) for (let k = 1; k < c.length; k++) link(c[k - 1], c[k]);
      const next = placed[i + 1];
      if (!next) return;
      const bottoms = p.cols.map((c) => c[c.length - 1]);
      const tops = next.cols.map((c) => c[0]);
      for (const a of bottoms) for (const b of tops) link(a, b);
    });
    let lastTurn = -1;
    for (const p of placed) {
      if (p.r.turn !== lastTurn) {
        lastTurn = p.r.turn;
        if (p.y > TOP) edges.append(sv('line', { x1: 8, x2: width - 8, y1: p.y - GY / 2, y2: p.y - GY / 2, class: 'p-turn-line' }));
      }
      for (const c of p.cols) for (const { n, x, y: ny } of c) {
        const g = sv('g', { class: `g-node ${n.state || 'idle'}`, transform: `translate(${x},${ny})` });
        g.append(sv('rect', { width: W, height: H, rx: 9 }));
        const k = sv('text', { x: 10, y: 15, class: 'kind' });
        k.textContent = n.kind;
        const label = sv('text', { x: 10, y: 31 });
        label.textContent = trim(n.label || '', 23);
        const d = sv('text', { x: 10, y: 43, class: 'n' });
        d.textContent = trim(n.detail || '', 27);
        const a = sv('text', { x: W - 8, y: 15, class: 'n', 'text-anchor': 'end' });
        a.textContent = n.attempts > 1 ? `try ${n.attempts}` : '';
        const title = sv('title');
        title.textContent = [n.kind, n.label, n.detail, n.state].filter(Boolean).join(' · ');
        g.append(k, label, d, a, title);
        nodes.append(g);
      }
    }
    svg.append(edges, nodes);
    return { total, shown: turns.length };
  }

  // ---------------------------------------------------------------- replay
  async function fillTargets() {
    await Promise.all([loadSessions(), loadWorkflows()]);
    const sel = $('#r-target');
    const cur = sel.value;
    const opts = [];
    for (const s of sortedEntities(state.sessions)) opts.push(el('option', { value: `session:${s.id}`, text: `session ${s.id}` }));
    for (const w of sortedEntities(state.workflows)) opts.push(el('option', { value: `workflow:${w.id}`, text: `workflow ${w.id}` }));
    sel.replaceChildren(...opts);
    if (cur) sel.value = cur;
  }

  $('#replay-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    const target = $('#r-target').value;
    if (!target) return;
    const btn = $('#r-run');
    btn.disabled = true;
    btn.textContent = 'Running…';
    const body = { mode: $('#r-mode').value, model: $('#r-model').value.trim() };
    if (target.startsWith('workflow:')) {
      body.target = 'workflow';
      body.instanceId = target.slice('workflow:'.length);
    } else {
      body.target = 'session';
      const [type, sid] = splitSession(target.slice('session:'.length));
      body.agentType = type;
      body.sessionId = sid;
    }
    try {
      const report = await api('api/replays', { method: 'POST', body: JSON.stringify(body) });
      state.selectedReport = report.id;
      await loadReplays();
      renderReport(report);
    } catch (e) {
      alert('Replay failed: ' + e.message);
    } finally {
      btn.disabled = false;
      btn.textContent = 'Run replay';
    }
  });

  async function loadReplays() {
    let list = [];
    try { list = await api('api/replays'); } catch (e) { console.warn(e); }
    $('#r-list').replaceChildren(...list.map((r) => el('li', { class: r.id === state.selectedReport ? 'sel' : '', onclick: () => openReport(r.id) },
      el('span', { class: 'id', text: `${r.mode} · ${r.target}` }),
      el('span', { class: 'badge ' + (r.diverged || r.matched !== r.compared ? 'bad' : 'ok'), text: `${r.matched}/${r.compared}` }),
      el('span', { class: 'what', text: `${r.model || 'same model'} · ${time(r.startedAt)}` }))));
  }

  async function openReport(id) {
    state.selectedReport = id;
    loadReplays();
    try { renderReport(await api(`api/replays/${encodeURIComponent(id)}`)); } catch (e) { console.warn(e); }
  }

  function renderReport(r) {
    $('#r-empty').hidden = true;
    $('#r-detail').hidden = false;
    $('#r-title').textContent = `${r.mode} replay of ${r.target}`;
    const ok = !r.diverged && r.matched === r.compared;
    const v = $('#r-verdict');
    v.textContent = r.diverged ? 'diverged' : ok ? 'all match' : `${r.compared - r.matched} differ`;
    v.className = 'badge ' + (ok ? 'ok' : 'bad');
    const kv = (k, val) => el('div', {}, el('b', { text: k }), el('span', { text: val }));
    $('#r-summary').replaceChildren(
      kv('Model', r.model || 'same as recorded'),
      kv('Prompt version', r.promptVersion || 'same as recorded'),
      kv('Matched', `${r.matched} of ${r.compared}`),
      kv('Tokens', `${r.recordedTokens} recorded → ${r.replayedTokens} replayed`),
      kv('Cost', `${money(r.recordedCost)} → ${money(r.replayedCost)}`),
      kv('Took', took(r.startedAt, r.finishedAt)));
    const div = $('#r-divergence');
    div.hidden = !r.divergence;
    div.textContent = r.divergence ? `Diverged: ${r.divergence}` : '';
    $('#r-notes').replaceChildren(...(r.notes || []).map((n) => el('p', { class: 'dim', text: n })));
    const fmt = (x) => (x == null ? '—' : typeof x === 'string' ? x : JSON.stringify(x, null, 2));
    $('#r-steps').replaceChildren(...(r.steps || []).map((st, i) => el('div', { class: 'r-step' + (st.match ? '' : ' miss') },
      el('div', { class: 'h' },
        el('span', { class: 'mark', text: st.match ? '✓' : '✗', style: `color:${st.match ? 'var(--finished)' : 'var(--failed)'}` }),
        el('span', { text: `${i + 1}. ${st.kind}` }),
        el('span', { class: 'mono dim', text: st.ref || '' }),
        st.note ? el('span', { class: 'dim', text: st.note }) : null,
        el('span', { class: 'dim', style: 'margin-left:auto', text: `${st.recordedTokens} → ${st.replayedTokens} tokens` })),
      el('div', {}, el('div', { class: 'col-h', text: 'Recorded' }), el('pre', { text: fmt(st.recorded) })),
      el('div', {}, el('div', { class: 'col-h', text: 'Replayed' }), el('pre', { text: fmt(st.replayed) })))));
  }

  // ---------------------------------------------------------------- start
  // ---------------------------------------------------------------- participants
  const refreshParticipants = debounce(() => loadParticipants(), 400);
  const ago = (iso) => {
    if (!iso) return '';
    const s = Math.max(0, Math.round((Date.now() - new Date(iso)) / 1000));
    return s < 60 ? `${s} s ago` : s < 3600 ? `${Math.round(s / 60)} min ago` : `${Math.round(s / 3600)} h ago`;
  };
  const presenceBadge = (p) => el('span', { class: 'badge ' + ({ AVAILABLE: 'ok', BUSY: 'run', AWAY: 'warn', OFFLINE: 'bad' }[p] || ''), text: p });
  async function loadParticipants() {
    let d;
    try { d = await api('api/participants'); } catch (e) { console.warn(e); return; }
    $('#p-people tbody').replaceChildren(...d.people.map((p) => el('tr', {},
      el('td', { class: 'mono', text: p.id }), el('td', { text: p.name || '' }),
      el('td', {}, presenceBadge(p.presence)), el('td', { class: 'num', text: p.open }),
      el('td', { text: (p.capabilities || []).join(', ') }))));
    $('#p-agents tbody').replaceChildren(...d.agents.map((p) => el('tr', {},
      el('td', { class: 'mono', text: p.id }), el('td', {}, presenceBadge(p.presence)),
      el('td', { text: (p.capabilities || []).join(', ') }))));
    $('#p-robots tbody').replaceChildren(...d.robots.map((r) => {
      const st = r.state || {};
      const where = st.x != null ? `x ${Number(st.x).toFixed(1)}, y ${Number(st.y).toFixed(1)}, battery ${st.battery}%` : '';
      const actions = el('td', {});
      if (d.demoMode) {
        actions.append(el('button', { class: 'link', type: 'button', text: 'fault', title: 'Its current or next task faults',
          onclick: () => fetch('api/demo/robot-fault', { method: 'POST', body: JSON.stringify({ robotId: r.id.slice(6) }) }).then(refreshParticipants) }),
        ' ',
        el('button', { class: 'link', type: 'button', text: r.online === false ? 'reconnect' : 'disconnect',
          onclick: () => fetch('api/demo/robot-connection', { method: 'POST',
            body: JSON.stringify({ robotId: r.id.slice(6), online: r.online === false }) }).then(refreshParticipants) }));
      }
      return el('tr', {},
        el('td', { class: 'mono', text: r.id }), el('td', {}, presenceBadge(r.presence)),
        el('td', { class: 'mono', text: r.task ? `${r.task} (${r.taskStatus})` : '' }),
        el('td', { text: (r.stale ? 'stale · ' : '') + ago(r.stateAt) }),
        el('td', { text: where }),
        el('td', { text: (r.capabilities || []).join(', ') }), actions);
    }));
    $('#p-triggers tbody').replaceChildren(...d.triggers.map((t) => el('tr', {},
      el('td', { class: 'mono', text: t.name }), el('td', { text: t.on }), el('td', { text: t.target }),
      el('td', { class: 'num', text: t.runs != null ? t.runs + (t.skipped ? ` (${t.skipped} skipped)` : '') : '' }),
      el('td', { class: 'mono', text: t.next ? time(t.next) : '' }))));
  }

  async function start() {
    try {
      const info = await api('api/info');
      state.info = info;
      $('#title').textContent = info.title || 'Durable Agents';
      document.title = `${info.title || 'Durable Agents'} · dev viewer`;
      $('#node').textContent = shortNode(info.node);
      $('#demo').hidden = !info.demoMode;
    } catch (e) { console.warn(e); }
    try {
      for (const a of await api('api/recent')) { logLine(a); noteEntity(a); }
    } catch (e) { console.warn(e); }
    connect();
    const first = (location.hash || '#workflows').slice(1);
    showTab(['workflows', 'cluster', 'sessions', 'participants', 'replay'].includes(first) ? first : 'workflows');
    setInterval(() => { if (state.tab === 'cluster') loadCluster(); }, 2500);
    setInterval(() => { if (state.tab === 'participants') loadParticipants(); }, 3000);
  }
  start();
})();
