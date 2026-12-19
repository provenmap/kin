// Shared helpers, the page's shared state and a small event bus. Every other module imports from here.

export const $ = (sel, root = document) => root.querySelector(sel);
export const $$ = (sel, root = document) => [...root.querySelectorAll(sel)];

export const el = (tag, attrs = {}, ...kids) => {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v == null) continue;
    if (k === 'class') n.className = v;
    else if (k === 'text') n.textContent = v;
    else if (k.startsWith('on')) n.addEventListener(k.slice(2), v);
    else n.setAttribute(k, v);
  }
  for (const kid of kids) if (kid != null) n.append(kid);
  return n;
};

const SVG = 'http://www.w3.org/2000/svg';
export const sv = (tag, attrs = {}) => {
  const n = document.createElementNS(SVG, tag);
  for (const [k, v] of Object.entries(attrs)) if (v != null) n.setAttribute(k, v);
  return n;
};

export const api = async (path, opts) => {
  const r = await fetch(path, opts);
  if (!r.ok) throw new Error(`${r.status} ${await r.text()}`);
  return r.json();
};

export const shortNode = (addr) => {
  if (!addr) return '?';
  const m = /@([^:]+):(\d+)/.exec(addr);
  return m ? `${m[1]}:${m[2]}` : addr;
};

export const time = (iso) => {
  if (!iso) return '';
  const d = new Date(iso);
  return d.toLocaleTimeString([], { hour12: false }) + '.' + String(d.getMilliseconds()).padStart(3, '0');
};

export const took = (a, b) => {
  if (!a || !b) return '';
  const ms = new Date(b) - new Date(a);
  return ms < 1000 ? `${ms} ms` : ms < 60000 ? `${(ms / 1000).toFixed(1)} s` : `${Math.round(ms / 60000)} min`;
};

export const ago = (iso) => {
  if (!iso) return '';
  const s = Math.max(0, Math.round((Date.now() - new Date(iso)) / 1000));
  return s < 60 ? `${s} s ago` : s < 3600 ? `${Math.round(s / 60)} min ago` : `${Math.round(s / 3600)} h ago`;
};

export const money = (v) => (v == null || v === '' ? '' : Number(v) === 0 ? '0' : Number(v).toFixed(5));
export const trim = (s, n) => (s && s.length > n ? s.slice(0, n - 1) + '…' : s || '');

export const debounce = (fn, ms) => {
  let t;
  return (...a) => { clearTimeout(t); t = setTimeout(() => fn(...a), ms); };
};

/** "type|id" session keys, as the hub and the session list use them. */
export function splitSession(id) {
  const i = id.indexOf('|');
  return [id.slice(0, i), id.slice(i + 1)];
}

export const state = {
  view: 'floor',
  info: null,
  workflows: new Map(),   // instanceId -> {id, name, lastKind, at, node, active, state, subjectId}
  sessions: new Map(),    // "type|id" -> {...}
  entityNode: new Map(),  // "workflow/id" -> node address
  paused: false,
};

/** A tiny publish/subscribe for activity notices and view changes. */
const handlers = new Map();
export const bus = {
  on(topic, fn) { (handlers.get(topic) || handlers.set(topic, []).get(topic)).push(fn); },
  emit(topic, arg) { for (const fn of handlers.get(topic) || []) { try { fn(arg); } catch (e) { console.warn(e); } } },
};

/** Remembers which node last reported an entity, and the list entry the Workflows and Sessions lists show. */
export function noteEntity(a) {
  const key = `${a.entityType}/${a.entityId}`;
  if (a.kind !== 'EntityStopped') state.entityNode.set(key, a.node);
  const map = a.entityType === 'workflow' ? state.workflows : a.entityType === 'session' ? state.sessions : null;
  if (!map) return;
  const old = map.get(a.entityId) || { id: a.entityId };
  const d = a.data || {};
  const name = d.workflowId || d.agentType || old.name;
  map.set(a.entityId, { ...old, name, lastKind: a.kind, at: a.at, node: a.kind === 'EntityStopped' ? old.node : a.node,
    active: a.kind !== 'EntityStopped', subjectId: d.subjectId || old.subjectId });
}

/** Merges a list from api/workflows or api/sessions into the shared map. */
export function mergeList(map, list) {
  for (const w of list) {
    const old = map.get(w.entityId) || {};
    map.set(w.entityId, { id: w.entityId, name: w.name || old.name, lastKind: w.lastKind || old.lastKind,
      at: w.at || old.at, node: w.node || old.node, active: w.active, state: w.state || old.state,
      subjectId: w.subjectId || old.subjectId });
  }
}

export function sortedEntities(map) {
  return [...map.values()].sort((a, b) => (b.at || '').localeCompare(a.at || '') || a.id.localeCompare(b.id));
}

export const presenceBadge = (p) =>
  el('span', { class: 'badge ' + ({ AVAILABLE: 'ok', BUSY: 'run', AWAY: 'warn', OFFLINE: 'bad' }[p] || ''), text: p });

/** True when the viewer asked for less motion: dots jump instead of flying, and pulses are not drawn. */
export const reducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;

/**
 * Keyboard access for everything drawn as clickable (graph nodes, call rows, step rows, map edges): each gets a tab
 * stop and the button role, and Enter or Space clicks it. Its <title>, when it has one, becomes its name.
 */
export function keyboardClicks(root = document.body) {
  const mark = (n) => {
    if (n.tabIndex >= 0 && n.hasAttribute('tabindex')) return;
    n.setAttribute('tabindex', '0');
    n.setAttribute('role', 'button');
    const t = n.querySelector(':scope > title');
    if (t && !n.hasAttribute('aria-label')) n.setAttribute('aria-label', t.textContent.split('\n')[0]);
  };
  const scan = (node) => {
    if (node.nodeType !== 1) return;
    if (node.classList.contains('clickable')) mark(node);
    for (const n of node.querySelectorAll('.clickable')) mark(n);
  };
  scan(root);
  new MutationObserver((list) => {
    for (const m of list) {
      if (m.type === 'attributes') scan(m.target);
      else m.addedNodes.forEach(scan);
    }
  }).observe(root, { childList: true, subtree: true, attributes: true, attributeFilter: ['class'] });
  root.addEventListener('keydown', (e) => {
    if ((e.key !== 'Enter' && e.key !== ' ') || !e.target.classList?.contains('clickable')) return;
    if (e.target.tagName === 'BUTTON' || e.target.tagName === 'A') return;
    e.preventDefault();
    e.target.dispatchEvent(new MouseEvent('click', { bubbles: true }));
  });
}

/** The state colours, read from the stylesheet so the projector theme changes them too. */
export function palette() {
  const cs = getComputedStyle(document.body);
  const v = (n) => cs.getPropertyValue(n).trim();
  return {
    running: v('--running'), waiting: v('--waiting'), retrying: v('--retrying'), failed: v('--failed'),
    finished: v('--finished'), idle: v('--idle-line'), ink: v('--ink'), dim: v('--dim'), line: v('--line'),
    panel: v('--panel'), bg: v('--bg'), accent: v('--accent'), downBg: v('--down-bg'),
  };
}
