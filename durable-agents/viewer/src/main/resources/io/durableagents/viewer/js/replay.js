// Replays: run one against a session or workflow instance, and read the reports.

import { $, el, api, state, time, took, money, splitSession, sortedEntities } from './ui.js';
import { register, go } from './router.js';
import { loadSessions } from './session.js';
import { loadWorkflows } from './workflow.js';

let selectedReport = null;

register('replay', {
  show(args) {
    loadReplays();
    fillTargets();
    if (args[0] && args[0] !== selectedReport) openReport(args[0]);
  },
});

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
    selectedReport = report.id;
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
  $('#r-list').replaceChildren(...list.map((r) => el('li', { class: r.id === selectedReport ? 'sel' : '', onclick: () => go('replay', r.id) },
    el('span', { class: 'id', text: `${r.mode} · ${r.target}` }),
    el('span', { class: 'badge ' + (r.diverged || r.matched !== r.compared ? 'bad' : 'ok'), text: `${r.matched}/${r.compared}` }),
    el('span', { class: 'what', text: `${r.model || 'same model'} · ${time(r.startedAt)}` }))));
}

async function openReport(id) {
  selectedReport = id;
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
