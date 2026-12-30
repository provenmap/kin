// Replays: run one against a session or workflow instance, and read the reports.

import { $, el, api, state, time, took, money, trim, splitSession, sortedEntities } from './ui.js';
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
  renderPaths(r);
  const fmt = (x) => (x == null ? '—' : typeof x === 'string' ? x : JSON.stringify(x, null, 2));
  $('#r-steps').replaceChildren(...(r.steps || []).map((st, i) => el('div', { class: 'r-step' + (st.match ? '' : ' miss') },
    el('div', { class: 'h' },
      el('span', { class: 'mark', text: st.match ? '✓' : '✗', style: `color:${st.match ? 'var(--finished)' : 'var(--failed)'}` }),
      el('span', { text: `${i + 1}. ${st.kind}` }),
      el('span', { class: 'mono dim', text: st.ref || '' }),
      st.note ? el('span', { class: 'dim', text: st.note }) : null,
      el('span', { class: 'dim', style: 'margin-left:auto', text: `${st.recordedTokens} → ${st.replayedTokens} tokens`
        + (st.recordedCost != null || st.replayedCost != null ? ` · ${money(st.recordedCost)} → ${money(st.replayedCost)}` : '') })),
    el('div', {}, el('div', { class: 'col-h', text: 'Recorded' }), el('pre', { text: fmt(st.recorded) })),
    el('div', {}, el('div', { class: 'col-h', text: 'Replayed' }), el('pre', { text: fmt(st.replayed) })))));
}

/** What a step chose, in a few words: the tools it called, or the start of its answer. */
function choice(x) {
  if (x == null) return { text: 'no step', none: true };
  if (typeof x !== 'object') return { text: trim(String(x), 70) };
  const tools = (x.toolCalls || []).map((t) => t.tool || t.name).filter(Boolean);
  if (tools.length) return { text: `calls ${tools.join(', ')}`, detail: x.text ? trim(x.text, 60) : '' };
  if (x.text != null) return { text: `answers: ${trim(x.text, 70)}` };
  if (x.tool) return { text: `calls ${x.tool}`, detail: brief(x.arguments) };
  if (x.result != null) return { text: `result: ${trim(typeof x.result === 'string' ? x.result : brief(x.result), 70)}` };
  return { text: brief(x) };
}

/** An object as "key value · key value", the values cut short; the reason-like long text last. */
function brief(o) {
  if (o == null || typeof o !== 'object') return o == null ? '' : trim(String(o), 70);
  const entries = Object.entries(o).sort(([, a], [, b]) => String(a).length - String(b).length);
  return trim(entries.map(([k, v]) => `${k} ${typeof v === 'object' ? JSON.stringify(v) : v}`).join(' · '), 90);
}

/**
 * The recorded path and the new path next to each other, one row per step, with the first difference marked.
 * After that row a run replay can take a different path; a step replay compares every step on the recorded inputs.
 */
export function renderPaths(r) {
  const steps = r.steps || [];
  const first = steps.findIndex((st) => !st.match);
  const box = $('#r-paths');
  const head = el('div', { class: 'rp-row rp-head' }, el('span'), el('span', { text: 'Recorded' }), el('span', { text: r.model ? `Replayed with ${r.model}` : 'Replayed' }));
  const rows = steps.map((st, i) => {
    const a = choice(st.recorded), b = choice(st.replayed);
    const cls = 'rp-row' + (st.match ? '' : ' miss') + (i === first ? ' first' : '');
    const cell = (c, side) => el('div', { class: `rp-step ${side}${c.none ? ' none' : ''}` },
      el('div', { text: c.text }), c.detail ? el('div', { class: 'dim', text: c.detail }) : null);
    return [
      i === first ? el('div', { class: 'rp-first', role: 'note', text: `First difference, at step ${i + 1}${st.note ? `: ${st.note}` : ''}` }) : null,
      el('div', { class: cls, 'aria-label': `Step ${i + 1}: ${st.match ? 'same' : 'different'}` },
        el('span', { class: 'rp-n', text: `${i + 1}` }), cell(a, 'rec'), cell(b, 'rep')),
    ];
  }).flat().filter(Boolean);
  box.replaceChildren(head, ...rows,
    el('p', { class: 'hint', text: first < 0 ? 'Both paths are the same.'
      : String(r.mode).toLowerCase() === 'run' ? 'From the first difference on, the replay followed its own path.'
        : 'A step replay gives each step the recorded inputs, so later steps can match again.' }));
}
