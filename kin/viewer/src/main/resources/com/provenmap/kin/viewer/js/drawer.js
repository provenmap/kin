// The step drawer: one step of a workflow instance, from its own events. Who did it, the decision, each attempt,
// its input and output (when the viewer shows payloads), and for an agent step the path the agent took.

import { $, el, api, time, took, trim } from './ui.js';
import { go } from './router.js';
import { drawPath } from './session.js';
import { loadCalls } from './calls.js';

let current = null; // {instanceId, stepKey}

export function closeDrawer() {
  current = null;
  $('#drawer').hidden = true;
  document.body.classList.remove('drawer-open');
}

/**
 * Opens the drawer on one step. ctx: {instanceId, stepKey, spec, status, plan, onExpandPlan, onClose}.
 */
export async function openDrawer(ctx) {
  const { instanceId, stepKey } = ctx;
  current = { instanceId, stepKey };
  const box = $('#drawer');
  box.hidden = false;
  document.body.classList.add('drawer-open');
  box.replaceChildren(el('div', { class: 'dim', text: 'Loading…' }));
  let d;
  try { d = await api(`api/workflows/${encodeURIComponent(instanceId)}/steps/${encodeURIComponent(stepKey)}`); }
  catch (e) { box.replaceChildren(el('div', { class: 'callout bad', text: e.message })); return; }
  if (!current || current.instanceId !== instanceId || current.stepKey !== stepKey) return;
  const step = (ctx.status.steps || []).find((x) => x.stepKey === stepKey) || {};
  const node = (ctx.spec && ctx.spec.nodes.find((n) => n.id === (step.nodeId || (d.events[0] || {}).nodeId))) || {};
  const events = d.events || [];
  const starts = events.filter((e) => e.type === 'StepStarted');
  const lastStart = starts[starts.length - 1] || {};
  const finished = [...events].reverse().find((e) => e.type === 'StepFinished');
  const payload = (ref) => {
    if (!ref) return el('div', { class: 'dim', text: 'none' });
    if (!d.payloadsShown) return el('div', { class: 'dim', text: 'Hidden. The viewer shows payloads only when started with showPayloads.' });
    const p = (d.payloads || {})[ref];
    if (!p || p.missing) return el('div', { class: 'dim', text: 'Not in the payload store: its subject was erased, or it was never written.' });
    return el('pre', { class: 'payload', text: p.truncated ? p.text + '\n…' : JSON.stringify(p, null, 2) });
  };

  const who = [];
  if (node.agent) who.push(`agent ${node.agent}`);
  if (node.tool) who.push(`tool ${node.tool}`);
  if (node.system) who.push(`system ${node.system}`);
  for (const e of events) {
    if (e.type === 'TaskAssigned') who.push(e.participant ? `offered to ${e.participant}` : 'waiting in the role inbox');
    if (e.type === 'TaskDeclined') who.push(`declined by ${e.participant}${e.reason ? ': ' + e.reason : ''}`);
    if (e.type === 'StepOutcomeResolved') who.push(`resolved by ${e.decidedBy}`);
    if (e.type === 'PlanAccepted') who.push(`plan v${e.planVersion} accepted by ${e.acceptedBy}`);
    if (e.type === 'PlanRejected') who.push(`plan v${e.planVersion} rejected by ${e.rejectedBy}`);
  }
  const decisions = events.flatMap((e) => e.type === 'DecisionTaken' ? [`took the branch to ${e.next}`]
    : e.type === 'StepOutcomeResolved' ? [`${e.decision.toLowerCase().replace('_', ' ')}`]
    : e.type === 'StepFinished' && e.next ? [`next: ${e.next}`] : []);

  const kv = (k, v) => (v == null || v === '' ? null : el('div', {}, el('b', { text: k }), el('span', { text: String(v) })));
  const parts = [
    el('div', { class: 'drawer-head' },
      el('div', {},
        el('div', { class: 'dim', text: `${node.type || step.type || ''} step` }),
        el('h3', { class: 'mono', text: stepKey })),
      el('button', { class: 'link', type: 'button', text: 'close', 'aria-label': 'Close the step', onclick: () => ctx.onClose() })),
    el('div', { class: 'kv' },
      kv('Node', node.name ? `${node.name} (${node.id})` : node.id),
      kv('Status', step.status),
      kv('Attempts', starts.length || step.attempt),
      kv('Started', time(step.startedAt || lastStart.at)),
      kv('Took', took(step.startedAt, step.finishedAt)),
      kv('Branch', step.branch)),
    who.length ? el('div', {}, el('h4', { text: 'Who' }), el('ul', { class: 'plain' }, ...who.map((w) => el('li', { text: w })))) : null,
    decisions.length ? el('div', {}, el('h4', { text: 'Decision' }), el('ul', { class: 'plain' }, ...decisions.map((w) => el('li', { text: w })))) : null,
    el('h4', { text: 'Attempts and events' }),
    el('ol', { class: 'drawer-events' }, ...events.map((e) => el('li', { class: /Failed|Unknown|Rejected|Declined/.test(e.type) ? 'bad' : '' },
      el('span', { class: 'mono dim', text: time(e.at) + ' ' }),
      el('span', { text: e.type }),
      el('span', { class: 'dim', text: ' ' + eventNote(e) })))),
  ];
  if (node.type === 'agent' || (ctx.plan && node.type === 'plan')) {
    parts.push(el('h4', { text: node.type === 'plan' ? 'The planning agent' : 'The path the agent took' }));
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', 'drawer-path');
    const wrap = el('div', { class: 'graph-wrap' });
    wrap.append(svg);
    parts.push(wrap);
    // An agent step runs in the instance's session or its own; a plan node's planner in "<instance>/<step>/planner".
    const sessionId = node.type === 'plan' ? `${instanceId}/${stepKey}/planner`
      : node.session === 'step' ? `${instanceId}/${stepKey}` : instanceId;
    const agent = node.agent;
    if (agent) {
      parts.push(el('button', { class: 'link', type: 'button', text: `open the ${agent} session and its transcript`,
        onclick: () => go('sessions', `${agent}|${sessionId}`) }));
      const callsBox = el('div', { class: 'drawer-calls' });
      parts.push(callsBox);
      api(`api/sessions/${encodeURIComponent(agent)}/${encodeURIComponent(sessionId)}/events`).then((evs) => {
        if (!current || current.stepKey !== stepKey) return;
        const mine = evs.filter((e) => e.turnId && e.turnId.startsWith(`${instanceId}/${stepKey}/`));
        drawPath(svg, mine, { turnWord: 'Attempt' });
        // The call tree, for a step whose agent called other agents.
        const called = [...mine].reverse().find((e) => e.type === 'AgentCallStarted' || e.type === 'TurnHandedOff');
        if (called) {
          callsBox.before(el('h4', { text: 'Calls to other agents' }));
          loadCalls(callsBox, agent, sessionId, called.turnId);
        }
      }).catch((e) => console.warn(e));
    }
  }
  if (ctx.plan && ctx.plan.child) {
    parts.push(el('h4', { text: `Plan v${ctx.plan.version}` }),
      el('div', { class: 'drawer-actions' },
        el('button', { class: 'btn', type: 'button', text: ctx.plan.expanded ? 'Hide the plan' : 'Show the plan here', onclick: () => ctx.onExpandPlan() }),
        el('button', { class: 'link', type: 'button', text: 'open it on its own', onclick: () => go('workflows', ctx.plan.child) })));
  }
  parts.push(el('h4', { text: 'Input' }), payload(lastStart.inputRef));
  parts.push(el('h4', { text: 'Output' }), payload(finished && finished.resultRef));
  if (finished && finished.stateRef) parts.push(el('h4', { text: 'Workflow state after this step' }), payload(finished.stateRef));
  box.replaceChildren(...parts.filter(Boolean));
}

function eventNote(e) {
  switch (e.type) {
    case 'StepStarted': return `attempt ${(e.attempt || 0) + 1}` + (e.taskId ? `, task ${trim(e.taskId, 30)}` : '') + (e.dueAt ? `, due ${time(e.dueAt)}` : '');
    case 'StepFinished': return e.next ? `→ ${e.next}` : '';
    case 'StepFailed': return `${e.kind}: ${e.message || ''}` + (e.willRetry ? `, retry at ${time(e.retryAt)}` : '');
    case 'TaskAssigned': return e.participant || 'role inbox';
    case 'TaskDeclined': return `${e.participant}${e.reason ? ': ' + e.reason : ''}`;
    case 'DecisionTaken': return `→ ${e.next}`;
    case 'StepOutcomeUnknown': return e.reason || '';
    case 'StepOutcomeResolved': return `${e.decision} by ${e.decidedBy}`;
    case 'HumanTaskEscalated': return `to ${e.role}`;
    case 'PlanProposed': return `v${e.planVersion}` + (e.needsApproval ? ', needs approval' : '');
    case 'PlanAccepted': return `v${e.planVersion} by ${e.acceptedBy}`;
    case 'PlanRejected': return `v${e.planVersion} by ${e.rejectedBy}: ${e.reason || ''}`;
    case 'PlanFailed': return e.failure || '';
    default: return '';
  }
}
