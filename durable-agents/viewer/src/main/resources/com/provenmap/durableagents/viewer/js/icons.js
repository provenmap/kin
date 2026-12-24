// Icons and agent colours for the work map. Each kind of participant has an icon; each agent has a colour of its own
// as well, and the application may name an icon for it. A name always stands beside them, so neither carries meaning alone.

import { sv } from './ui.js';

// Line icons on a 24 by 24 grid.
const PATHS = {
  spark: 'M12 3l2 6.5L20.5 12 14 14.5 12 21l-2-6.5L3.5 12 10 9.5z',
  tag: 'M3.5 12.5V4.5a1 1 0 0 1 1-1h8L21 12l-8.5 8.5zM8 8h.01',
  chat: 'M4 4.5h16v11.5H11l-5 4v-4H4zM8 9h8M8 12h5',
  pin: 'M12 21.5s7-6.5 7-11.5a7 7 0 0 0-14 0c0 5 7 11.5 7 11.5zM12 12.5a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5z',
  plan: 'M10 6h10M10 12h10M10 18h10M3.5 6l1.5 1.5L7.5 4.5M3.5 12l1.5 1.5 2.5-3M3.5 18l1.5 1.5 2.5-3',
  approve: 'M12 3l8 3v6c0 4.5-3.5 7.5-8 9-4.5-1.5-8-4.5-8-9V6zM8.5 12l2.5 2.5 4.5-5',
  app: 'M3.5 5h17v14h-17zM3.5 9.5h17M6.5 7.25h.01M9 7.25h.01',
  bolt: 'M13 3L5 13.5h6L10 21l8.5-11H12.5z',
  clock: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM12 7v5l3.5 2',
  flow: 'M4 4h6v5H4zM14 15h6v5h-6zM7 9v4.5a4 4 0 0 0 4 4h3',
  wrench: 'M20.5 7.5a5 5 0 0 1-6.7 5.2L7.5 19a2 2 0 0 1-2.8-2.8l6.5-6.3A5 5 0 0 1 16.5 3.5L14 6.5l3.5 3.5z',
  outside: 'M14 4h6v6M20 4l-9 9M17 13.5V20H4V7h6.5',
  inbox: 'M3.5 13l3-8.5h11l3 8.5v6.5h-17zM3.5 13H9l1 2.5h4l1-2.5h5.5',
  person: 'M12 11.5a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM4.5 20.5c0-4 3.3-6 7.5-6s7.5 2 7.5 6',
  robot: 'M5 8.5h14V19H5zM12 8.5V4.5M12 4.5h.01M9 13h.01M15 13h.01M9.5 16h5M2.5 12v3.5M21.5 12v3.5',
};
const KIND = { app: 'app', trigger: 'bolt', workflow: 'flow', agent: 'spark', tool: 'wrench', system: 'outside',
  role: 'inbox', person: 'person', robot: 'robot' };

/** How many agents get a colour of their own. Any more share a neutral one and are told apart by icon and name. */
export const AGENT_COLOURS = 5;

let looks = new Map(); // participant id -> {icon, tint}

/** Learns each participant's look. Agents are coloured in name order, so a restart gives the same colours. */
export function learnLooks(nodes) {
  const agents = nodes.filter((n) => n.kind === 'agent').map((n) => n.id).sort();
  looks = new Map(nodes.map((n) => {
    const i = agents.indexOf(n.id);
    return [n.id, { icon: PATHS[n.icon] ? n.icon : KIND[n.kind], tint: i < 0 ? '' : i < AGENT_COLOURS ? `tint-${i + 1}` : 'tint-other' }];
  }));
}

export function look(id) {
  const kind = (id || '').split(':')[0];
  return looks.get(id) || { icon: KIND[kind] || 'spark', tint: kind === 'agent' ? 'tint-other' : '' };
}

/** A participant's icon on a small tile: solid in an agent's colour, plain for everything else. */
export function tile(id, x, y, size) {
  const { icon, tint } = look(id);
  const pad = size * 0.18;
  const g = sv('g', { class: `ic k-${(id || '').split(':')[0]} ${tint}`, transform: `translate(${x},${y})` });
  g.append(sv('rect', { width: size, height: size, rx: size * 0.24, class: 'ic-tile' }),
    sv('path', { d: PATHS[icon], class: 'ic-line', transform: `translate(${pad},${pad}) scale(${(size - 2 * pad) / 24})` }));
  return g;
}

/** The same tile inside a line of text. */
export function inlineTile(id, size = 17) {
  const s = sv('svg', { width: size, height: size, viewBox: `0 0 ${size} ${size}`, class: 'ic-inline', 'aria-hidden': 'true' });
  s.append(tile(id, 0, 0, size));
  return s;
}
