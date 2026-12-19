// The participants board: people, agents, robots and triggers as cards. A task that moves from one participant to
// another flies from card to card. Agent cards show spend today against the daily budget.

import { $, el, sv, api, state, bus, time, ago, debounce, presenceBadge, money, reducedMotion } from './ui.js';
import { register } from './router.js';
import { budgetBar } from './costs.js';

let timer = null;
let tick = null;
let last = null;
const holders = new Map(); // taskId -> participant id, from the inbox notices

register('participants', {
  show() {
    loadParticipants();
    clearInterval(timer);
    clearInterval(tick);
    timer = setInterval(() => { if (state.view === 'participants' && !state.paused) loadParticipants(); }, 3000);
    tick = setInterval(countdowns, 1000);
  },
  hide() { clearInterval(timer); clearInterval(tick); timer = tick = null; },
});

const refreshParticipants = debounce(() => loadParticipants(), 400);

bus.on('activity', (a) => {
  const d = a.data || {};
  if (a.entityType === 'inbox') {
    const before = holders.get(a.entityId);
    if (a.kind === 'TaskOpened') holders.set(a.entityId, d.assignee || (d.role ? `role:${d.role}` : null));
    if (a.kind === 'TaskAssigned') {
      holders.set(a.entityId, d.assignee);
      if (state.view === 'participants' && before && d.assignee && before !== d.assignee) fly(before, d.assignee);
    }
    if (a.kind === 'TaskClosed') holders.delete(a.entityId);
  }
  if (state.view !== 'participants') return;
  if (a.kind === 'TriggerFired') flash(`[data-trigger="${CSS.escape(a.entityId)}"]`);
  if (['robot', 'participant', 'inbox', 'trigger', 'agent'].includes(a.entityType)) refreshParticipants();
});

async function loadParticipants() {
  let d, agents;
  try { [d, agents] = await Promise.all([api('api/participants'), api('api/agents').catch(() => ({ agents: [] }))]); }
  catch (e) { console.warn(e); return; }
  last = d;
  renderPeople(d.people);
  renderAgents(agents.agents || [], d.agents);
  renderRobots(d.robots, d.demoMode);
  renderTriggers(d.triggers);
}

const light = (p) => el('i', { class: `light ${(p || '').toLowerCase()}`, title: p });

function renderPeople(people) {
  $('#p-people').replaceChildren(...people.map((p) => el('div', { class: 'pcard', 'data-pid': p.id },
    el('div', { class: 'pc-head' }, light(p.presence), el('b', { text: p.name || p.id }), el('span', { class: 'mono dim', text: p.id })),
    el('div', { class: 'pc-big' }, el('span', { class: 'num', text: p.open }), el('span', { class: 'dim', text: p.open === 1 ? ' open task' : ' open tasks' })),
    el('div', { class: 'dim', text: p.oldestTaskAt ? `oldest opened ${ago(p.oldestTaskAt)}` : 'no open task' }),
    el('div', { class: 'chips' }, ...(p.capabilities || []).map((c) => el('span', { class: 'chip', text: c }))))));
}

function renderAgents(agents, registered) {
  const reg = new Map((registered || []).map((r) => [r.id.replace(/^agent:/, ''), r]));
  $('#p-agents').replaceChildren(...agents.map((a) => {
    const r = reg.get(a.type);
    const version = a.activeVersion && a.activeVersion !== a.latestVersion ? `v${a.activeVersion} (latest v${a.latestVersion})` : `v${a.latestVersion}`;
    return el('div', { class: 'pcard', 'data-pid': `agent:${a.type}` },
      el('div', { class: 'pc-head' }, light(a.paused ? 'AWAY' : r ? r.presence : 'AVAILABLE'),
        el('b', { text: a.type }), el('span', { class: 'dim', text: version }),
        a.paused ? el('span', { class: 'badge warn', text: 'paused' }) : null),
      budgetBar(a),
      el('div', { class: 'dim', text: `${a.openTasks || 0} open approval${a.openTasks === 1 ? '' : 's'} or questions` }),
      r ? el('div', { class: 'chips' }, ...(r.capabilities || []).map((c) => el('span', { class: 'chip', text: c }))) : null);
  }));
}

function renderRobots(robots, demoMode) {
  $('#p-robots').replaceChildren(...robots.map((r) => {
    const st = r.state || {};
    const where = st.x != null ? `x ${Number(st.x).toFixed(1)}, y ${Number(st.y).toFixed(1)}` + (st.battery != null ? `, battery ${st.battery}%` : '') : '';
    const lightState = r.online === false ? 'OFFLINE' : r.stale ? 'AWAY' : r.presence;
    const actions = demoMode ? el('div', { class: 'pc-actions' },
      el('button', { class: 'link', type: 'button', text: 'fault', title: 'Its current or next task faults',
        onclick: () => fetch('api/demo/robot-fault', { method: 'POST', body: JSON.stringify({ robotId: r.id.slice(6) }) }).then(refreshParticipants) }),
      el('button', { class: 'link', type: 'button', text: r.online === false ? 'reconnect' : 'disconnect',
        onclick: () => fetch('api/demo/robot-connection', { method: 'POST',
          body: JSON.stringify({ robotId: r.id.slice(6), online: r.online === false }) }).then(refreshParticipants) })) : null;
    return el('div', { class: 'pcard', 'data-pid': r.id },
      el('div', { class: 'pc-head' }, light(lightState), el('b', { text: r.id.replace(/^robot:/, '') }), presenceBadge(r.presence)),
      el('div', { class: 'mono', text: r.task ? `${r.task} (${r.taskStatus})` : 'no task' }),
      el('div', { class: 'dim', text: (r.stale ? 'report is stale · ' : '') + (r.stateAt ? `last report ${ago(r.stateAt)}` : 'no report yet') }),
      where ? el('div', { class: 'dim', text: where }) : null,
      actions);
  }));
  drawBays(robots);
}

/** A simple bay grid, when the fleet reports positions. */
function drawBays(robots) {
  const placed = robots.filter((r) => r.state && r.state.x != null && r.state.y != null);
  const svg = $('#p-bays');
  svg.parentElement.hidden = !placed.length;
  if (!placed.length) return;
  const xs = placed.map((r) => Number(r.state.x)), ys = placed.map((r) => Number(r.state.y));
  const maxX = Math.max(10, ...xs), maxY = Math.max(10, ...ys);
  const w = 520, h = 200, pad = 20;
  svg.setAttribute('viewBox', `0 0 ${w} ${h}`);
  svg.replaceChildren();
  for (let i = 0; i <= 10; i++) {
    svg.append(sv('line', { x1: pad + (i * (w - 2 * pad)) / 10, x2: pad + (i * (w - 2 * pad)) / 10, y1: pad, y2: h - pad, class: 'bay-line' }));
  }
  for (let i = 0; i <= 4; i++) {
    svg.append(sv('line', { x1: pad, x2: w - pad, y1: pad + (i * (h - 2 * pad)) / 4, y2: pad + (i * (h - 2 * pad)) / 4, class: 'bay-line' }));
  }
  for (const r of placed) {
    const x = pad + (Number(r.state.x) / maxX) * (w - 2 * pad), y = pad + (Number(r.state.y) / maxY) * (h - 2 * pad);
    const g = sv('g', { class: `bay-bot ${r.online === false ? 'off' : r.task ? 'busy' : 'free'}` });
    g.append(sv('circle', { cx: x, cy: y, r: 7 }));
    const t = sv('text', { x: x + 10, y: y + 4 });
    t.textContent = r.id.replace(/^robot:/, '');
    const title = sv('title');
    title.textContent = `${r.id}: ${r.task || 'no task'}`;
    g.append(t, title);
    svg.append(g);
  }
}

function renderTriggers(triggers) {
  $('#p-triggers').replaceChildren(...triggers.map((t) => el('div', { class: 'trow', 'data-trigger': t.name },
    el('b', { class: 'mono', text: t.name }),
    el('span', { text: t.on }),
    el('span', { class: 'dim', text: `starts ${t.target}` }),
    el('span', { class: 'num', text: t.runs != null ? `${t.runs} runs` + (t.skipped ? `, ${t.skipped} skipped` : '') : '' }),
    el('span', { class: 'count mono', 'data-next': t.next || '', text: '' }))));
  countdowns();
}

function countdowns() {
  for (const c of document.querySelectorAll('#p-triggers .count')) {
    const next = c.dataset.next;
    if (!next) { c.textContent = 'on event'; continue; }
    const s = Math.round((new Date(next) - Date.now()) / 1000);
    c.textContent = s > 0 ? `next in ${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}` : 'due now';
  }
}

function flash(selector) {
  const n = document.querySelector(selector);
  if (!n) return;
  n.classList.remove('flash');
  void n.offsetWidth;
  n.classList.add('flash');
}

/** A task chip flies from the card of the participant who had it to the one who has it now. */
function fly(fromId, toId) {
  if (reducedMotion()) { flash(`[data-pid="${CSS.escape(toId)}"]`); return; }
  const from = document.querySelector(`[data-pid="${CSS.escape(fromId)}"]`);
  const to = document.querySelector(`[data-pid="${CSS.escape(toId)}"]`);
  if (!from || !to) { if (to) flash(`[data-pid="${CSS.escape(toId)}"]`); return; }
  const a = from.getBoundingClientRect(), b = to.getBoundingClientRect();
  const chip = el('div', { class: 'flying', text: 'task' });
  chip.style.left = `${a.left + a.width / 2 - 20}px`;
  chip.style.top = `${a.top + 20}px`;
  document.body.append(chip);
  requestAnimationFrame(() => {
    chip.style.transform = `translate(${b.left - a.left}px, ${b.top - a.top}px)`;
  });
  setTimeout(() => { chip.remove(); flash(`[data-pid="${CSS.escape(toId)}"]`); }, 1300);
}
