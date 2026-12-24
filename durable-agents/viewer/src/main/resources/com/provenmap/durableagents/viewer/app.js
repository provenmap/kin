// Durable Agents dev viewer. Plain JavaScript modules, no build step. This file starts the page: the live feed,
// the activity log, pause and the projector theme. Each view lives in its own module under js/.

import { $, el, api, state, bus, noteEntity, shortNode, time, money, keyboardClicks } from './js/ui.js';
import { startRouter } from './js/router.js';
import './js/floor.js';
import './js/workmap.js';
import './js/workflow.js';
import './js/session.js';
import './js/participants.js';
import './js/replay.js';

// ------------------------------------------------------------------------------------------- activity log

const logEl = $('#log');
$('#log-toggle').addEventListener('click', (e) => {
  logEl.classList.toggle('collapsed');
  e.target.textContent = logEl.classList.contains('collapsed') ? 'show' : 'hide';
});

/** One notice as a short sentence. Notices without a sentence fall back to their kind and main fields. */
function describe(a) {
  const d = a.data || {};
  const who = a.entityType === 'session' ? (d.agentType || a.entityId.split('|')[0]) : a.entityId;
  switch (a.kind) {
    case 'WorkflowStarted': return `${d.workflowId || 'workflow'} started` + (d.startedBy ? ` by ${d.startedBy}` : '');
    case 'StepStarted': return `step ${d.nodeId} started (${d.type})` + (d.attempt > 1 ? `, attempt ${d.attempt}` : '');
    case 'StepFinished': return `step ${d.nodeId} finished`;
    case 'StepFailed': return `step ${d.nodeId} failed: ${d.kind || ''} ${d.message || ''}`;
    case 'StepRetried': return `step ${d.nodeId} will retry`;
    case 'TaskAssigned': return `task ${d.nodeId || ''} assigned to ${d.participant || d.assignee}`;
    case 'TaskOpened': return `task opened for ${d.assignee || 'role ' + d.role}` + (d.title ? `: ${d.title}` : '');
    case 'TaskClosed': return `task closed by ${d.by}`;
    case 'WorkflowCompleted': return `${d.workflowId || 'workflow'} completed`;
    case 'TurnStarted': return `${who} started a turn on ${d.model}` + (d.skills ? ` with ${d.skills}` : '');
    case 'ModelCallFinished': return `${who} model call: ${d.inputTokens}/${d.outputTokens} tokens, cost ${money(d.cost)}`
      + (d.toolCalls ? `, chose ${d.toolCalls} tool${d.toolCalls > 1 ? 's' : ''}` : ', answered');
    case 'ModelCallFailed': return `${who} model call failed: ${d.kind}` + (d.fallback ? `, switching to ${d.fallback}` : d.willRetry ? ', will retry' : '');
    case 'ToolCallStarted': return `${who} called ${d.tool}`;
    case 'ToolCallFinished': return `${d.tool} returned` + (d.isError ? ' an error' : '');
    case 'ApprovalRequested': return `${who} asks ${d.role} to approve ${d.tool}`;
    case 'ApprovalDecided': return `${d.decision || 'decided'} by ${d.decidedBy || d.by || '?'}`;
    case 'AgentCallStarted': return `${who} ${d.mode === 'START' ? 'started' : 'called'} ${(d.to || '').replace('agent:', '')}`;
    case 'TurnHandedOff': return `${who} handed off to ${(d.to || '').replace('agent:', '')}`;
    case 'TurnCompleted': return `${who} answered: ${d.inputTokens + d.outputTokens} tokens, cost ${money(d.cost)}`;
    case 'TurnFailed': return `${who} turn failed: ${d.failureKind}`;
    case 'TriggerFired': return `trigger ${a.entityId} started ${d.name}`;
    case 'RobotTaskAccepted': return `robot ${a.entityId} took a task`;
    case 'RobotTaskDone': return `robot ${a.entityId} finished its task`;
    case 'ControlAction': return `${d.by || 'someone'}: ${d.action} ${d.target || ''} (${d.outcome || ''})`;
    case 'EntityStarted': return `${a.entityType} started on this node`;
    case 'EntityStopped': return `${a.entityType} stopped on this node`;
    default: {
      const bits = [];
      for (const k of ['nodeId', 'model', 'tool', 'attempt', 'status', 'decision', 'failureKind', 'kind', 'version']) {
        if (d[k] != null && d[k] !== '') bits.push(`${k} ${d[k]}`);
      }
      return bits.join(', ');
    }
  }
}

function logLine(a) {
  const bad = /Fail|Unknown|Exceeded|Rejected|Stopped|Refused/.test(a.kind);
  const wait = /Approval|Escalated|Paused|TaskOpened|TaskAssigned/.test(a.kind);
  const li = el('li', { title: JSON.stringify(a.data || {}) },
    el('span', { class: 't', text: time(a.at) + ' ' }),
    el('span', { class: 'n', text: shortNode(a.node) + ' ' }),
    el('span', { class: 'e', text: `${a.entityType}/${a.entityId} ` }),
    el('span', { class: 'k' + (bad ? ' bad' : wait ? ' wait' : ''), text: a.kind + ' ' }),
    el('span', { text: describe(a) }));
  const atBottom = logEl.scrollTop + logEl.clientHeight >= logEl.scrollHeight - 4;
  logEl.append(li);
  while (logEl.children.length > 400) logEl.firstChild.remove();
  if (atBottom) logEl.scrollTop = logEl.scrollHeight;
}

// ------------------------------------------------------------------------------------------- live feed and pause

let held = [];

function onActivity(a) {
  if (state.paused) {
    held.push(a);
    if (held.length > 5000) held = held.slice(-5000);
    $('#pause').textContent = `Paused · ${held.length} new`;
    return;
  }
  logLine(a);
  noteEntity(a);
  bus.emit('activity', a);
}

function setPaused(p) {
  state.paused = p;
  document.body.classList.toggle('paused', p);
  const b = $('#pause');
  b.textContent = p ? 'Paused' : 'Pause';
  b.setAttribute('aria-pressed', String(p));
  b.title = p ? 'Live updates held. Press p to resume.' : 'Hold the screen still (p)';
  if (!p) {
    const list = held;
    held = [];
    for (const a of list) onActivity(a);
    bus.emit('resumed');
  }
}
$('#pause').addEventListener('click', () => setPaused(!state.paused));
bus.on('toggle-pause', () => setPaused(!state.paused));

function connect() {
  const live = $('#live');
  const es = new EventSource('api/stream');
  es.onopen = () => { live.className = 'live on'; live.title = 'Live feed connected'; };
  es.onerror = () => { live.className = 'live off'; live.title = 'Live feed disconnected; retrying'; };
  es.onmessage = (m) => {
    if (!m.data) return;
    try {
      const msg = JSON.parse(m.data);
      // The server sends notices in batches every 250 ms.
      for (const a of Array.isArray(msg) ? msg : [msg]) onActivity(a);
    } catch (e) { console.warn(e); }
  };
}

// ------------------------------------------------------------------------------------------- theme

function setTheme(projector) {
  document.body.classList.toggle('projector', projector);
  localStorage.setItem('da-viewer-theme', projector ? 'projector' : 'light');
  $('#theme').setAttribute('aria-pressed', String(projector));
  bus.emit('theme');
}
$('#theme').addEventListener('click', () => setTheme(!document.body.classList.contains('projector')));
bus.on('toggle-theme', () => setTheme(!document.body.classList.contains('projector')));
setTheme(localStorage.getItem('da-viewer-theme') === 'projector');

// ------------------------------------------------------------------------------------------- start

async function start() {
  try {
    const info = await api('api/info');
    state.info = info;
    $('#title').textContent = info.title || 'Durable Agents';
    document.title = `${info.title || 'Durable Agents'} · dev viewer`;
    $('#node').textContent = shortNode(info.node);
    $('#demo').hidden = !info.demoMode;
    if (info.demoMode) $('#sub').textContent = 'dev viewer';
    if (info.firstView === 'map') {
      if (!location.hash) history.replaceState(null, '', '#/map');
      // The map tells the story in sentences; the raw notices are one click away.
      logEl.classList.add('collapsed');
      $('#log-toggle').textContent = 'show';
    }
  } catch (e) { console.warn(e); }
  try {
    for (const a of await api('api/recent')) { logLine(a); noteEntity(a); }
  } catch (e) { console.warn(e); }
  connect();
  keyboardClicks();
  startRouter();
}
start();
