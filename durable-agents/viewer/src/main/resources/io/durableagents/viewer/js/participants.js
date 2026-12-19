// People, agents, robots and triggers that take task nodes' work.

import { $, el, api, state, bus, time, ago, debounce, presenceBadge } from './ui.js';
import { register } from './router.js';

let timer = null;

register('participants', {
  show() {
    loadParticipants();
    clearInterval(timer);
    timer = setInterval(() => { if (state.view === 'participants' && !state.paused) loadParticipants(); }, 3000);
  },
  hide() { clearInterval(timer); timer = null; },
});

const refreshParticipants = debounce(() => loadParticipants(), 400);

bus.on('activity', (a) => {
  if (state.view === 'participants' && ['robot', 'participant', 'inbox', 'trigger'].includes(a.entityType)) refreshParticipants();
});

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
