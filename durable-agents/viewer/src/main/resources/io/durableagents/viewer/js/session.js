// Agent sessions: the list, one session's events, tokens per model call, and the path the agent took.

import { $, el, sv, api, state, bus, time, money, trim, debounce, splitSession, sortedEntities, mergeList } from './ui.js';
import { register, go } from './router.js';
import { loadCalls } from './calls.js';

let selected = null;
let allTurns = false; // draw every turn of the path, not only the last three
let showEvents = false; // the Events table instead of the transcript
let allTranscript = false;

function setShow(events) {
  showEvents = events;
  $('#s-show-events').setAttribute('aria-pressed', String(events));
  $('#s-show-transcript').setAttribute('aria-pressed', String(!events));
  $('#s-events').hidden = !events;
  $('#s-transcript').hidden = events;
  if (selected) loadTimeline(selected);
}
$('#s-show-events').addEventListener('click', () => setShow(true));
$('#s-show-transcript').addEventListener('click', () => setShow(false));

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
  if (!showEvents) loadTranscript(id, type, sid);
  showCalls(id, type, sid, events);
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


// ------------------------------------------------------------------------------------------- transcript

let callsTurn = null; // {session, turnId} whose calls are drawn

/** Draws a turn's calls: the turn picked in the transcript, else the latest turn that called another agent. */
function showCalls(id, type, sid, events, turnId, n) {
  if (!turnId) {
    if (callsTurn && callsTurn.session === id) return;
    const withCalls = [...events].reverse().find((e) => e.type === 'AgentCallStarted' || e.type === 'TurnHandedOff');
    const last = [...events].reverse().find((e) => e.type === 'TurnStarted');
    const pick = withCalls || last;
    if (!pick) { $('#s-calls').replaceChildren(); $('#s-calls-note').textContent = ''; return; }
    turnId = pick.turnId;
  }
  callsTurn = { session: id, turnId };
  const turns = [...new Set(events.filter((e) => e.turnId).map((e) => e.turnId))];
  $('#s-calls-note').textContent = `turn ${n || turns.indexOf(turnId) + 1} of ${turns.length}; pick another with "calls" in the transcript`;
  loadCalls($('#s-calls'), type, sid, turnId);
}

async function loadTranscript(id, type, sid) {
  let d;
  try { d = await api(`api/sessions/${encodeURIComponent(type)}/${encodeURIComponent(sid)}/transcript`); }
  catch (e) { console.warn(e); return; }
  if (selected !== id || showEvents) return;
  renderTranscript(d);
}

/** Text for a payload: plain text where the payload is text, else its JSON. */
function payloadView(d, ref, cls = '') {
  if (!ref) return null;
  if (!d.payloadsShown) return el('div', { class: 'tx-hidden', text: 'payload hidden (the viewer shows payloads only with showPayloads)' });
  const p = (d.payloads || {})[ref];
  if (!p || p.missing) return el('div', { class: 'tx-hidden', text: 'not in the payload store: erased, or never written' });
  if (p.truncated) return el('pre', { class: `tx-body ${cls}`, text: p.text + '\n…' });
  const text = typeof p === 'string' ? p
    : typeof p.text === 'string' && Object.keys(p).length <= 3 ? p.text
    : typeof p.content === 'string' ? p.content
    : JSON.stringify(p, null, 2);
  return el('pre', { class: `tx-body ${cls}`, text });
}

function renderTranscript(d) {
  const box = $('#s-transcript');
  const turns = [];
  const byId = new Map();
  for (const e of d.events) {
    if (!e.turnId) continue;
    let t = byId.get(e.turnId);
    if (!t) { t = { id: e.turnId, events: [] }; byId.set(e.turnId, t); turns.push(t); }
    t.events.push(e);
  }
  const shown = allTranscript ? turns : turns.slice(-10);
  const parts = [];
  if (turns.length > shown.length) {
    parts.push(el('button', { class: 'link', type: 'button', text: `show all ${turns.length} turns`,
      onclick: () => { allTranscript = true; renderTranscript(d); } }));
  }
  shown.forEach((t) => parts.push(renderTurn(d, t, turns.indexOf(t) + 1)));
  if (!turns.length) parts.push(el('div', { class: 'dim', text: 'No turns yet.' }));
  box.replaceChildren(...parts);
}

function renderTurn(d, t, n) {
  const start = t.events.find((e) => e.type === 'TurnStarted') || {};
  const lines = [];
  const line = (cls, who, ...rest) => lines.push(el('div', { class: `tx-line ${cls}` }, el('span', { class: 'tx-who', text: who }), ...rest));
  const toolNames = new Map();
  for (const e of t.events) {
    switch (e.type) {
      case 'TurnStarted': line('in', 'input', payloadView(d, e.inputRef)); break;
      case 'ModelCallFinished': {
        const calls = e.toolCalls || [];
        line('model', e.model || 'model',
          el('span', { class: 'tx-meta', text: `${e.inputTokens} in / ${e.outputTokens} out · cost ${money(e.cost)}` }),
          calls.length ? null : payloadView(d, e.responseRef, 'reply'));
        for (const c of calls) {
          toolNames.set(c.toolCallId, c.tool);
          line('call', `→ ${c.tool}`, el('span', { class: 'tx-meta', text: 'chosen by the model' }), payloadView(d, c.argsRef, 'args'));
        }
        break;
      }
      case 'ModelCallFailed': line('bad', 'model', el('span', { text: `${e.errorKind}: ${e.message || ''}` + (e.willRetry ? ' (will retry)' : '') + (e.switchToFallback ? ` → ${e.fallbackModel}` : '') })); break;
      case 'ApprovalRequested': line('human', e.role || 'approval', el('span', { text: `asked to ${e.mode === 'PROPOSE_ONLY' ? 'carry out' : 'approve'} ${e.tool}` })); break;
      case 'ApprovalEscalated': line('human', e.role, el('span', { text: 'escalated' })); break;
      case 'ApprovalDecided': line('human', e.decidedBy || 'someone', el('span', { text: `${(e.decision || '').toLowerCase()}` + (e.note ? `: ${e.note}` : '') })); break;
      case 'ToolCallFinished': line(e.isError ? 'bad' : 'tool', `← ${e.tool}`, e.isError ? el('span', { class: 'tx-meta', text: 'error, sent back to the model' }) : null, payloadView(d, e.resultRef, 'result')); break;
      case 'ToolCallFailed': line('bad', `← ${e.tool}`, el('span', { text: `${e.kind}: ${e.message || ''}` })); break;
      case 'ToolOutcomeUnknown': line('human', `← ${e.tool}`, el('span', { text: `outcome unknown (${e.reason}); a person decides` })); break;
      case 'ToolOutcomeResolved': line('human', e.decidedBy, el('span', { text: `${e.decision.toLowerCase().replace('_', ' ')} ${toolNames.get(e.toolCallId) || ''}` })); break;
      case 'AgentCallStarted': line('agent', `⇢ ${e.agentType}`,
        el('span', { text: `${e.mode === 'START' ? 'started' : 'called'} through ${e.tool} ` }),
        el('button', { class: 'link', type: 'button', text: 'open that session', onclick: () => go('sessions', `${e.agentType}|${e.sessionId}`) })); break;
      case 'AgentResultArrived': line('agent', `⇠ ${e.agentType}`, el('span', { text: `answered (${(e.status || 'done').toLowerCase()})` })); break;
      case 'TurnHandedOff': line('agent', `⇒ ${e.agentType}`, el('span', { text: 'handed the conversation over ' }),
        el('button', { class: 'link', type: 'button', text: 'follow it', onclick: () => go('sessions', `${e.agentType}|${e.sessionId}`) })); break;
      case 'HookApplied': line('hook', `hook ${e.hookId}`, el('span', { text: `${e.decision.toLowerCase()} at ${e.point.toLowerCase().replace(/_/g, ' ')}` + (e.text ? `: ${e.text}` : '') })); break;
      case 'OutputRejected': line('bad', 'check', el('span', { text: `output rejected: ${e.reason}` })); break;
      case 'HistorySummarised': line('model', e.model || 'model', el('span', { text: `summarised ${e.replacedItems} earlier items` })); break;
      case 'BudgetExceeded': line('bad', 'budget', el('span', { text: `${e.scope}: ${e.message}` })); break;
      case 'SessionPaused': line('human', e.by, el('span', { text: 'paused the session' + (e.reason ? `: ${e.reason}` : '') })); break;
      case 'SessionResumed': line('human', e.by, el('span', { text: 'resumed the session' })); break;
      case 'TurnCompleted': line('out', 'answer', el('span', { class: 'tx-meta', text: `${e.inputTokens + e.outputTokens} tokens · cost ${money(e.cost)}` }), payloadView(d, e.outputRef, 'reply')); break;
      case 'TurnFailed': line('bad', 'failed', el('span', { text: `${e.failureKind}: ${e.message || ''}` })); break;
      case 'TurnCancelled': line('bad', 'cancelled', el('span', { text: `by ${e.by}` + (e.reason ? `: ${e.reason}` : '') })); break;
      default: break;
    }
  }
  const head = [`Turn ${n}`, start.agentVersion && `agent v${start.agentVersion}`,
    start.promptId && `prompt ${start.promptId} v${start.promptVersion}`, start.model && `model ${start.model}`,
    start.skills && start.skills.length ? `skills ${start.skills.join(', ')}` : null].filter(Boolean).join(' · ');
  const [type, sid] = splitSession(selected);
  return el('section', { class: 'tx-turn' },
    el('div', { class: 'tx-head' }, el('b', { text: head }), el('span', { class: 'mono dim', text: ` ${trim(t.id, 48)} · ${time(start.at)} ` }),
      el('button', { class: 'link', type: 'button', text: 'calls', title: 'Draw this turn\'s calls above',
        onclick: () => showCalls(selected, type, sid, d.events, t.id, n) })),
    ...lines);
}
