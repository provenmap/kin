// Agent sessions: the list, one session's events, tokens per model call, and the path the agent took.

import { $, el, sv, api, state, bus, time, money, trim, debounce, splitSession, sortedEntities, mergeList } from './ui.js';
import { register, go } from './router.js';

let selected = null;
let allTurns = false; // draw every turn of the path, not only the last three

register('sessions', {
  show(args) {
    loadSessions();
    const id = args[0];
    if (id && id !== selected) selectSession(id, false);
    else if (!id && selected) { selected = null; $('#s-empty').hidden = false; $('#s-detail').hidden = true; renderSessionList(); }
  },
});

$('#s-path-all').addEventListener('click', () => {
  allTurns = !allTurns;
  if (selected) loadTimeline(selected);
});

const refreshSession = debounce(() => selected && loadTimeline(selected), 250);
const refreshList = debounce(() => state.view === 'sessions' && renderSessionList(), 200);

bus.on('activity', (a) => {
  if (a.entityType !== 'session') return;
  refreshList();
  if (a.entityId === selected && state.view === 'sessions') refreshSession();
});

export async function loadSessions() {
  try { mergeList(state.sessions, await api('api/sessions')); } catch (e) { console.warn(e); }
  renderSessionList();
}

function renderSessionList() {
  const ul = $('#s-list');
  const items = sortedEntities(state.sessions);
  $('#s-count').textContent = items.length ? `(${items.length})` : '';
  ul.replaceChildren(...items.map((x) => {
    const [type, sid] = splitSession(x.id);
    return el('li', { class: x.id === selected ? 'sel' : '', title: x.id, onclick: () => go('sessions', x.id) },
      el('span', { class: 'id', text: sid }),
      el('span', { class: 'dim', text: x.at ? time(x.at) : '' }),
      el('span', { class: 'what', text: [type, x.lastKind].filter(Boolean).join(' · ') }));
  }));
}

function selectSession(id) {
  selected = id;
  renderSessionList();
  loadTimeline(id);
}

async function loadTimeline(id) {
  const [type, sid] = splitSession(id);
  let events;
  try { events = await api(`api/sessions/${encodeURIComponent(type)}/${encodeURIComponent(sid)}/events`); } catch (e) { console.warn(e); return; }
  if (selected !== id) return;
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
  const shown = drawPath($('#s-path'), events, { maxTurns: allTurns ? 0 : 3 });
  const more = $('#s-path-all');
  more.hidden = shown.total <= 3;
  more.textContent = allTurns ? 'show the last 3 turns' : `show all ${shown.total} turns`;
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

export function drawPath(svg, events, opts = {}) {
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
