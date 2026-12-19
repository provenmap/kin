// A turn's calls as a call tree and a waterfall in one: each model call, tool call and call to another agent is a
// row, indented under the turn that made it, with a bar on one time axis. A call to another agent opens into that
// agent's own turn, down the chain. A hand-off ends the turn with an arrow to the session that took over.

import { el, sv, api, time, took, money, trim } from './ui.js';
import { go } from './router.js';

export async function loadCalls(box, agentType, sessionId, turnId) {
  box.replaceChildren(el('div', { class: 'dim', text: 'Loading the calls…' }));
  let tree;
  try {
    tree = await api(`api/sessions/${encodeURIComponent(agentType)}/${encodeURIComponent(sessionId)}/turns/${encodeURIComponent(turnId)}/calls`);
  } catch (e) { box.replaceChildren(el('div', { class: 'dim', text: e.message })); return null; }
  drawCalls(box, tree);
  return tree;
}

/** Flattens the tree into rows: [{depth, kind, label, startedAt, finishedAt, status, note, open}] */
function rows(tree) {
  const out = [];
  const walk = (t, depth) => {
    out.push({ depth, kind: 'turn', label: `${t.agentType} turn`, startedAt: t.startedAt, finishedAt: t.finishedAt,
      status: t.status, note: [t.model, t.tokens != null && `${t.tokens} tokens`, t.cost && `cost ${money(t.cost)}`].filter(Boolean).join(' · '),
      open: () => go('sessions', `${t.agentType}|${t.sessionId}`) });
    for (const it of t.items || []) {
      const note = [it.mode && it.kind === 'agent' ? it.mode.toLowerCase() : null, it.attempts > 1 ? `${it.attempts} attempts` : null,
        it.approval ? `approval: ${it.approval}` : null, it.tokens != null ? `${it.tokens} tokens` : null,
        it.cost ? `cost ${money(it.cost)}` : null, it.note || null].filter(Boolean).join(' · ');
      const label = it.kind === 'model' ? `model ${it.name}` : it.kind === 'tool' ? it.name : `→ ${it.name}`;
      out.push({ depth: depth + 1, kind: it.kind, label, startedAt: it.startedAt, finishedAt: it.finishedAt, status: it.status, note,
        open: it.kind === 'agent' && it.sessionId ? () => go('sessions', `${it.name}|${it.sessionId}`) : null });
      if (it.child) walk(it.child, depth + 2);
    }
    if (t.handedOffTo) {
      out.push({ depth: depth + 1, kind: 'handoff', label: `⇒ ${t.handedOffTo.agentType}`, startedAt: t.finishedAt, finishedAt: t.finishedAt,
        status: 'handed off', note: 'the conversation continues there',
        open: () => go('sessions', `${t.handedOffTo.agentType}|${t.handedOffTo.sessionId}`) });
    }
  };
  walk(tree, 0);
  return out;
}

export function drawCalls(box, tree) {
  const list = rows(tree);
  const times = list.flatMap((r) => [r.startedAt, r.finishedAt]).filter(Boolean).map((t) => new Date(t).getTime());
  const now = Date.now();
  const t0 = Math.min(...times), t1 = Math.max(...times, tree.finishedAt ? 0 : now);
  const span = Math.max(1, t1 - t0);
  const ROW = 22, LABEL = 400, W = Math.max(720, box.clientWidth || 720), RIGHT = 12, TOP = 18;
  const svg = sv('svg', { class: 'calls', viewBox: `0 0 ${W} ${TOP + list.length * ROW + 6}`, role: 'group',
    'aria-label': 'Calls made in this turn, on one time axis' });
  svg.setAttribute('height', TOP + list.length * ROW + 6);
  const x = (ms) => LABEL + ((ms - t0) / span) * (W - LABEL - RIGHT);
  const l0 = sv('text', { x: LABEL, y: 11, class: 'tl-label' });
  l0.textContent = time(new Date(t0).toISOString());
  const l1 = sv('text', { x: W - RIGHT, y: 11, class: 'tl-label', 'text-anchor': 'end' });
  l1.textContent = `+${took(new Date(t0).toISOString(), new Date(t1).toISOString())}`;
  svg.append(l0, l1);
  list.forEach((r, i) => {
    const y = TOP + i * ROW;
    const cls = { finished: 'finished', completed: 'finished', running: 'running', waiting: 'waiting', retrying: 'retrying',
      failed: 'failed', error: 'retrying', cancelled: 'failed', 'handed off': 'comp' }[r.status] || 'idle';
    const g = sv('g', { class: `call-row k-${r.kind} ${cls}${r.open ? ' clickable' : ''}` });
    const name = sv('text', { x: 6 + r.depth * 14, y: y + 14, class: 'call-name' });
    name.textContent = trim(r.label, 34 - r.depth * 2);
    const note = sv('text', { x: LABEL - 6, y: y + 14, class: 'call-note', 'text-anchor': 'end' });
    note.textContent = trim(r.note, 40);
    const a = r.startedAt ? new Date(r.startedAt).getTime() : t0;
    const b = r.finishedAt ? new Date(r.finishedAt).getTime() : now;
    const bar = sv('rect', { x: x(a), y: y + 4, width: Math.max(3, x(b) - x(a)), height: ROW - 9, rx: 3, class: 'call-bar' });
    const title = sv('title');
    title.textContent = `${r.label}: ${r.status}` + (r.startedAt ? `, ${time(r.startedAt)}` : '') + (r.finishedAt ? ` – ${time(r.finishedAt)} (${took(r.startedAt, r.finishedAt)})` : '')
      + (r.note ? `\n${r.note}` : '');
    g.append(name, note, bar, title);
    if (r.open) g.addEventListener('click', r.open);
    svg.append(g);
  });
  const agents = list.filter((r) => r.kind === 'agent').length;
  box.replaceChildren(
    el('div', { class: 'hint', text: agents ? `${agents} call${agents > 1 ? 's' : ''} to other agents. Click an agent row to open its session.`
      : 'This turn called no other agent.' }),
    el('div', { class: 'graph-wrap' }, svg));
}
