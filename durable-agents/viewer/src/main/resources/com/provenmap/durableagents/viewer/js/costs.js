// The cost and budget strip: per agent type, spend and tokens today against the daily budget, as a bar that turns
// amber at 80% and red at 100%; per workflow type, the average model cost per finished instance.

import { el, money } from './ui.js';

/** One agent's use today against its daily budget. Spend is used when the budget sets one, else tokens. */
export function budgetBar(a) {
  const spend = Number(a.spendToday || 0), tokens = Number(a.tokensToday || 0);
  const spendCap = a.dailySpendBudget != null ? Number(a.dailySpendBudget) : 0;
  const tokenCap = Number(a.dailyTokenBudget || 0);
  const [used, cap, what] = spendCap > 0 ? [spend, spendCap, 'spend'] : [tokens, tokenCap, 'tokens'];
  const pct = cap > 0 ? used / cap : null;
  const level = pct == null ? 'none' : pct >= 1 ? 'over' : pct >= 0.8 ? 'near' : 'ok';
  const label = cap > 0
    ? `${what === 'spend' ? money(used) : used.toLocaleString()} of ${what === 'spend' ? money(cap) : cap.toLocaleString()} ${what} today (${Math.round(pct * 100)}%)`
    : `${money(spend)} spend, ${tokens.toLocaleString()} tokens today · no daily budget` + (a.usageFrom && a.usageFrom.startsWith('viewer') ? ' (counted by this viewer)' : '');
  return el('div', { class: `budget ${level}`, title: label },
    el('div', { class: 'bar' }, el('i', { style: `width:${pct == null ? 0 : Math.min(100, pct * 100).toFixed(1)}%` })),
    el('div', { class: 'blabel', text: label }));
}

/** The strip on the floor. */
export function costStrip(data) {
  const agents = (data && data.agents) || [];
  const workflows = (data && data.workflows) || [];
  return [
    el('div', { class: 'cost-col' },
      el('div', { class: 'cost-h', text: `Agents today (${data ? data.day : ''}, UTC)` }),
      ...agents.map((a) => el('div', { class: 'cost-row' },
        el('span', { class: 'mono', text: a.type }),
        a.paused ? el('span', { class: 'badge warn', text: 'paused' }) : el('span'),
        budgetBar(a)))),
    el('div', { class: 'cost-col' },
      el('div', { class: 'cost-h', text: 'Average model cost per finished instance' }),
      ...(workflows.length ? workflows.map((w) => el('div', { class: 'cost-row wf' },
        el('span', { class: 'mono', text: w.workflowId }),
        el('span', { class: 'num', text: money(w.averageCost) }),
        el('span', { class: 'dim', text: `${w.instances} instance${w.instances === 1 ? '' : 's'}` })))
        : [el('div', { class: 'dim', text: 'No instance has finished since the viewer started.' })])),
  ];
}
