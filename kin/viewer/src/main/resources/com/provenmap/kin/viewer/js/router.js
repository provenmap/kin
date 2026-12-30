// URL links for every view, keyboard shortcuts and the search box.
//
//   #/floor                       the live floor (first screen)
//   #/map[/<instance>]            the work map, optionally following one workflow instance
//   #/workflows[/<instance>]      a workflow instance
//   #/sessions[/<type|id>]        an agent session
//   #/participants
//   #/replay[/<report>]
//
// A link can be pasted into chat and opens the same view. Old links (#workflows, #cluster) still work.

import { $, $$, el, api, state, bus, mergeList, sortedEntities, splitSession, trim } from './ui.js';

export const VIEWS = ['floor', 'map', 'workflows', 'sessions', 'participants', 'replay'];
const views = new Map();

/** A view module registers itself with show(args), called whenever the URL points at it. */
export function register(name, view) { views.set(name, view); }

export function parse(hash = location.hash) {
  let h = (hash || '').replace(/^#\/?/, '');
  if (h === 'cluster' || h === '') h = 'floor';
  const [path, query = ''] = h.split('?');
  const parts = path.split('/').map(decodeURIComponent);
  let name = parts.shift();
  if (!VIEWS.includes(name)) name = 'floor';
  return { name, args: parts.filter((p) => p !== ''), query: new URLSearchParams(query) };
}

/** Points the URL at a view. The hashchange listener does the rest. */
export function go(name, ...args) {
  const path = '#/' + [name, ...args.filter((a) => a != null && a !== '').map(encodeURIComponent)].join('/');
  if (location.hash === path) route();
  else location.hash = path;
}

let current = null;
export function route() {
  const r = parse();
  state.view = r.name;
  for (const b of $$('.tabs button')) {
    b.classList.toggle('active', b.dataset.tab === r.name);
    if (b.dataset.tab === r.name) b.setAttribute('aria-current', 'page'); else b.removeAttribute('aria-current');
  }
  for (const s of $$('.tab')) s.classList.toggle('active', s.id === `tab-${r.name}`);
  const v = views.get(r.name);
  if (current && current !== v && current.hide) current.hide();
  current = v;
  if (v) v.show(r.args, r.query);
  bus.emit('route', r);
}

export function startRouter() {
  for (const b of $$('.tabs button')) b.addEventListener('click', () => go(b.dataset.tab));
  window.addEventListener('hashchange', route);
  document.addEventListener('keydown', onKey);
  setupSearch();
  route();
}

// ------------------------------------------------------------------------------------------- shortcuts

const KEYS = { 1: 'floor', 2: 'map', 3: 'workflows', 4: 'sessions', 5: 'participants', 6: 'replay' };

function onKey(e) {
  if (e.metaKey || e.ctrlKey || e.altKey) return;
  const typing = /^(INPUT|SELECT|TEXTAREA)$/.test(document.activeElement && document.activeElement.tagName);
  if (e.key === 'Escape') {
    if (typing) document.activeElement.blur();
    closeResults();
    bus.emit('escape');
    return;
  }
  if (typing) return;
  if (KEYS[e.key]) { go(KEYS[e.key]); e.preventDefault(); return; }
  if (e.key === '/') { $('#search').focus(); e.preventDefault(); return; }
  if (e.key === 'p') { bus.emit('toggle-pause'); return; }
  if (e.key === 't') { bus.emit('toggle-theme'); return; }
  if (e.key === '?') { $('#keys').hidden = !$('#keys').hidden; }
}

// ------------------------------------------------------------------------------------------- search

let results = [];
let picked = 0;

function setupSearch() {
  const box = $('#search');
  box.addEventListener('focus', loadLists);
  box.addEventListener('input', () => { find(box.value); });
  box.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowDown') { picked = Math.min(results.length - 1, picked + 1); draw(); e.preventDefault(); }
    else if (e.key === 'ArrowUp') { picked = Math.max(0, picked - 1); draw(); e.preventDefault(); }
    else if (e.key === 'Enter' && results[picked]) { open(results[picked]); e.preventDefault(); }
  });
  box.addEventListener('blur', () => setTimeout(closeResults, 150));
}

let loaded = 0;
async function loadLists() {
  if (Date.now() - loaded < 5000) return;
  loaded = Date.now();
  try {
    const [w, s] = await Promise.all([api('api/workflows'), api('api/sessions')]);
    mergeList(state.workflows, w);
    mergeList(state.sessions, s);
    find($('#search').value);
  } catch (e) { console.warn(e); }
}

/** Matches instance ids, session ids, workflow and agent names, and subject ids. Payload text is not searched. */
function find(q) {
  q = q.trim().toLowerCase();
  results = [];
  picked = 0;
  if (!q) { closeResults(); return; }
  const hit = (x) => [x.id, x.name, x.subjectId].some((v) => v && String(v).toLowerCase().includes(q));
  for (const w of sortedEntities(state.workflows)) if (hit(w)) results.push({ kind: 'workflow', ...w });
  for (const s of sortedEntities(state.sessions)) if (hit(s)) results.push({ kind: 'session', ...s });
  results = results.slice(0, 12);
  draw();
}

function draw() {
  const ul = $('#search-results');
  ul.hidden = false;
  if (!results.length) {
    ul.replaceChildren(el('li', { class: 'none', text: 'Nothing found. Search looks at ids, names and subject ids.' }));
    return;
  }
  ul.replaceChildren(...results.map((r, i) => {
    const label = r.kind === 'session' ? splitSession(r.id)[1] : r.id;
    return el('li', { class: i === picked ? 'sel' : '', onmousedown: () => open(r) },
      el('span', { class: 'k', text: r.kind }),
      el('span', { class: 'mono', text: trim(label, 44) }),
      el('span', { class: 'dim', text: [r.name, r.subjectId && `subject ${r.subjectId}`].filter(Boolean).join(' · ') }));
  }));
}

function open(r) {
  closeResults();
  $('#search').value = '';
  $('#search').blur();
  go(r.kind === 'workflow' ? 'workflows' : 'sessions', r.id);
}

function closeResults() {
  const ul = $('#search-results');
  if (ul) ul.hidden = true;
}
