// An instance's timeline (a Gantt strip: one bar per step, from start to finish, waits shaded) and the scrubber's
// state rebuilding: the instance as it was after any one of its events, worked out in the page from the events the
// viewer already loaded. No server call.

import { sv, time } from './ui.js';

/** Node types whose time is spent waiting for someone or something outside the engine. */
export const WAITS = new Set(['human', 'task', 'external', 'timer', 'event', 'subflow', 'plan']);

/**
 * The instance as it was just after events[0..upto]: a status object shaped like api/workflows/{id}'s "status",
 * with the fields the graph, the step table and the timeline read.
 */
export function statusAt(events, upto) {
  const steps = new Map();
  const s = { status: 'RUNNING', steps: [], active: [], startedAt: null, finishedAt: null };
  for (let i = 0; i <= upto && i < events.length; i++) {
    const e = events[i];
    const st = e.stepKey ? steps.get(e.stepKey) : null;
    switch (e.type) {
      case 'WorkflowStarted': s.startedAt = e.at; s.workflowId = e.workflowId; s.version = e.version; break;
      case 'StepStarted':
        steps.set(e.stepKey, { stepKey: e.stepKey, nodeId: e.nodeId, type: e.nodeType, branch: e.branch, status: 'STARTED',
          attempt: e.attempt, startedAt: (st && st.startedAt) || e.at, finishedAt: null });
        break;
      case 'StepFinished': if (st) Object.assign(st, { status: 'FINISHED', finishedAt: e.at }); break;
      case 'DecisionTaken':
        steps.set(e.stepKey, { stepKey: e.stepKey, nodeId: e.nodeId, type: 'decision', branch: e.branch, status: 'FINISHED',
          attempt: 1, startedAt: e.at, finishedAt: e.at, message: `→ ${e.next}` });
        break;
      case 'StepFailed':
        if (st) Object.assign(st, { status: e.willRetry ? 'RETRYING' : 'FAILED', message: `${e.kind}: ${e.message || ''}`,
          finishedAt: e.willRetry ? null : e.at });
        break;
      case 'StepOutcomeUnknown': if (st) st.status = 'OUTCOME_UNKNOWN'; break;
      case 'StepOutcomeResolved': if (st) Object.assign(st, { status: e.decision === 'FAIL' ? 'FAILED' : 'FINISHED', finishedAt: e.at }); break;
      case 'WorkflowCompleted': s.status = 'COMPLETED'; s.finishedAt = e.at; break;
      case 'WorkflowFailed': s.status = 'FAILED'; s.finishedAt = e.at; s.failure = e.message; s.failureKind = e.kind; break;
      case 'WorkflowCancelled': s.status = 'CANCELLED'; s.finishedAt = e.at; break;
      default: break;
    }
  }
  s.steps = [...steps.values()];
  s.active = s.steps.filter((x) => x.status === 'STARTED' || x.status === 'RETRYING' || x.status === 'OUTCOME_UNKNOWN')
    .map((x) => ({ nodeId: x.nodeId, state: x.status === 'RETRYING' ? 'WAITING_RETRY' : x.status }));
  return s;
}

/** A one-line description of an event, for the scrubber's label. */
export function eventLabel(e) {
  const what = e.nodeId || e.stepKey || '';
  return `${e.type}${what ? ' ' + what : ''} · ${time(e.at)}`;
}

/**
 * Draws the Gantt strip. Bars run from a step's start to its finish (or to `now` while it runs); waits for people,
 * systems, robots and timers are hatched. Clicking a bar calls onPick(stepKey).
 */
export function drawTimeline(svg, s, onPick, now = Date.now()) {
  const steps = [...(s.steps || [])].filter((x) => x.startedAt).sort((a, b) => a.startedAt.localeCompare(b.startedAt));
  const width = Math.max(600, svg.clientWidth || svg.parentElement.clientWidth || 800);
  const ROW = 20, LABEL = 150, TOP = 22, RIGHT = 16;
  const height = TOP + Math.max(1, steps.length) * ROW + 8;
  svg.setAttribute('viewBox', `0 0 ${width} ${height}`);
  svg.setAttribute('height', height);
  svg.replaceChildren();
  if (!steps.length) {
    const t = sv('text', { x: 10, y: 30, class: 'tl-label' });
    t.textContent = 'No step has started.';
    svg.append(t);
    return;
  }
  const defs = sv('defs');
  const pat = sv('pattern', { id: 'tl-hatch', width: 6, height: 6, patternUnits: 'userSpaceOnUse', patternTransform: 'rotate(45)' });
  pat.append(sv('rect', { width: 6, height: 6, class: 'tl-hatch-bg' }), sv('line', { x1: 0, y1: 0, x2: 0, y2: 6, class: 'tl-hatch-line' }));
  defs.append(pat);
  svg.append(defs);
  const t0 = new Date(s.startedAt || steps[0].startedAt).getTime();
  const end = Math.max(...steps.map((x) => new Date(x.finishedAt || (s.finishedAt || now)).getTime()), t0 + 1000);
  const span = end - t0;
  const x = (ms) => LABEL + ((ms - t0) / span) * (width - LABEL - RIGHT);
  // Ticks: about six, at round seconds or minutes.
  const unit = [1000, 2000, 5000, 10000, 15000, 30000, 60000, 120000, 300000, 600000, 1800000, 3600000].find((u) => span / u <= 7) || 3600000;
  for (let t = 0; t <= span; t += unit) {
    const tx = x(t0 + t);
    svg.append(sv('line', { x1: tx, x2: tx, y1: TOP - 6, y2: height - 4, class: 'tl-tick' }));
    const l = sv('text', { x: tx + 2, y: 12, class: 'tl-label' });
    l.textContent = unit >= 60000 ? `${Math.round(t / 60000)} min` : `${Math.round(t / 1000)} s`;
    svg.append(l);
  }
  steps.forEach((st, i) => {
    const y = TOP + i * ROW;
    const a = new Date(st.startedAt).getTime();
    const b = new Date(st.finishedAt || s.finishedAt || now).getTime();
    const cls = { FINISHED: 'finished', STARTED: 'running', FAILED: 'failed', RETRYING: 'retrying', OUTCOME_UNKNOWN: 'waiting' }[st.status] || 'idle';
    const g = sv('g', { class: `tl-row ${cls}`, 'data-step': st.stepKey });
    const label = sv('text', { x: 4, y: y + 13, class: 'tl-name' });
    label.textContent = st.stepKey.length > 22 ? st.stepKey.slice(0, 21) + '…' : st.stepKey;
    const w = Math.max(2, x(b) - x(a));
    const bar = sv('rect', { x: x(a), y: y + 3, width: w, height: ROW - 7, rx: 3, class: 'tl-bar' });
    g.append(label, bar);
    if (WAITS.has(st.type)) g.append(sv('rect', { x: x(a), y: y + 3, width: w, height: ROW - 7, rx: 3, fill: 'url(#tl-hatch)', class: 'tl-wait' }));
    const title = sv('title');
    title.textContent = `${st.stepKey} (${st.type}) ${st.status}: ${time(st.startedAt)}` + (st.finishedAt ? ` – ${time(st.finishedAt)}` : ', still running')
      + (WAITS.has(st.type) ? ' · waiting on someone or something outside the engine' : '');
    g.append(title);
    g.addEventListener('click', () => onPick(st.stepKey));
    svg.append(g);
  });
  if (!s.finishedAt) {
    const nx = x(now);
    svg.append(sv('line', { x1: nx, x2: nx, y1: TOP - 6, y2: height - 4, class: 'tl-now' }));
  }
}
