// One piece of work a person started from the work map, told as it happens. This module turns the activity notices
// that belong to it into short moves ("return-request asks returns-classifier: Classify the return") and hands them
// out one at a time, so the map can play them at a pace a person can follow. The system does not wait for the map.

const label = (id) => (id || '').slice((id || '').indexOf(':') + 1);

const decode = (s) => { try { return decodeURIComponent(s.replace(/\+/g, ' ')); } catch (e) { return s; } };

export class Run {
  /** @param started {note, entityType, entityId} @param steps workflow id -> node id -> {name, type} */
  constructor(started, steps) {
    this.note = started.note;
    this.entityType = started.entityType;
    this.entityId = started.entityId;
    this.steps = steps || {};
    this.owned = new Set([`${started.entityType}/${started.entityId}`]);
    this.askers = new Map();   // session id -> who asked it
    this.holders = new Map();  // task id -> who holds it
    this.workers = new Map();  // step key -> who a workflow handed the step to
    this.workflow = null;      // "workflow:<id>", from the first notice that names it
    this.moves = [];
    this.shown = 0;            // how many moves the map has played
    this.done = false;
    if (started.entityType === 'session') this.askers.set(started.entityId, 'app:application');
  }

  /** The moves played so far. */
  get played() { return this.moves.slice(0, this.shown); }
  get waiting() { return this.moves.length - this.shown; }
  get finished() { return this.done && this.waiting === 0; }

  owns(a) {
    const d = a.data || {};
    if (this.owned.has(`${a.entityType}/${a.entityId}`)) return true;
    if (a.entityType === 'inbox') {
      const [kind, entity] = a.entityId.split(':');
      return this.owned.has(`${kind}/${decode(entity || '')}`);
    }
    if (this.entityType === 'workflow') {
      // A step's agent session is "<agent>|<instance>/<step>"; a plan runs as "<instance>~<step>".
      if (a.entityType === 'session') return a.entityId.includes(`|${this.entityId}/`) || a.entityId.includes(`|${this.entityId}~`);
      if (a.entityType === 'workflow') return a.entityId.startsWith(`${this.entityId}~`);
    }
    return false;
  }

  /** Adds what a notice says to the story. Returns true when it added a move. */
  add(a) {
    if (!this.owns(a)) return false;
    const m = this.move(a);
    if (!m) return false;
    this.moves.push({ at: a.at, ...m });
    return true;
  }

  step(d) {
    const s = (this.steps[d.workflowId] || {})[d.nodeId];
    return { name: s ? s.name : d.nodeId, type: s ? s.type : d.type };
  }

  move(a) {
    const d = a.data || {};
    const child = a.entityType === 'workflow' && a.entityId !== this.entityId;
    if (a.entityType === 'workflow') {
      if (!child && d.workflowId) this.workflow = `workflow:${d.workflowId}`;
      return this.workflowMove(a, d, this.workflow || `workflow:${d.workflowId}`, child);
    }
    if (a.entityType === 'session') return this.sessionMove(a, d, `agent:${a.entityId.split('|')[0]}`);
    if (a.entityType === 'inbox') return this.inboxMove(a, d);
    return null;
  }

  workflowMove(a, d, me, child) {
    const step = this.step(d);
    switch (a.kind) {
      case 'WorkflowStarted':
        return child ? { focus: me, text: `${label(me)} runs the steps the planner wrote` }
          : { from: d.from || 'app:application', to: me, text: `${d.from && d.from.startsWith('trigger:') ? 'The trigger ' + label(d.from) : 'The application'} starts the ${label(me)} workflow` };
      case 'StepStarted': {
        if (d.to) this.workers.set(d.stepKey, d.to);
        const again = d.attempt > 1 ? ` (attempt ${d.attempt})` : '';
        if (d.type === 'agent') return { from: me, to: d.to, text: `${label(me)} asks the ${label(d.to)} agent: ${step.name}${again}` };
        if (d.type === 'plan') return { from: me, to: d.to, text: `${label(me)} asks the ${label(d.to)} agent to write a plan: ${step.name}${again}` };
        if (d.type === 'tool') return { from: me, to: d.to, text: `${label(me)} calls the tool ${label(d.to)}${child ? ', a step of the plan' : ': ' + step.name}${again}` };
        if (d.type === 'external') return { from: me, to: d.to, text: `${label(me)} hands over to ${label(d.to)}: ${step.name}${again}` };
        if (d.type === 'event') return { focus: me, text: `${label(me)} waits for an event: ${step.name}`, wait: true };
        if (d.type === 'timer') return { focus: me, text: `${label(me)} waits on a timer: ${step.name}`, wait: true };
        return null;
      }
      case 'DecisionTaken': {
        const next = this.step({ ...d, nodeId: d.next });
        return { focus: me, text: `${label(me)} decides "${step.name}" and goes to: ${next.name}` };
      }
      case 'TaskAssigned': {
        if (!d.to) return null;
        this.workers.set(d.stepKey, d.to);
        const kind = d.to.split(':')[0];
        const who = kind === 'robot' ? `the robot ${label(d.to)}` : kind === 'agent' ? `the ${label(d.to)} agent`
          : kind === 'role' ? `the ${label(d.to)} inbox` : label(d.to);
        return { from: me, to: d.to, text: `${label(me)} gives ${who} a task: ${step.name}`, person: kind === 'person' || kind === 'role', wait: true };
      }
      case 'StepFinished': {
        const who = this.workers.get(d.stepKey);
        if (step.type === 'external' || (who && who.startsWith('robot:'))) return { from: who, to: me, back: true, text: `${label(who)} reports back: ${step.name} is done` };
        if (step.type === 'event') return { focus: me, text: `The event arrived: ${step.name}` };
        return null;
      }
      case 'StepFailed': return { focus: me, bad: true, text: `Step "${step.name}" failed: ${d.message || d.kind || ''}` };
      case 'StepRetried': return { focus: me, text: `${label(me)} tries "${step.name}" again` };
      case 'TaskEscalated': case 'HumanTaskEscalated':
        return { focus: me, text: `Nobody answered in time, so "${step.name}" goes to someone else` };
      case 'WorkflowCompleted': case 'WorkflowFailed': case 'WorkflowCancelled': {
        if (child) return null;
        this.done = true;
        return { focus: me, end: true, bad: a.kind !== 'WorkflowCompleted',
          text: a.kind === 'WorkflowCompleted' ? `${label(me)} is finished` : `${label(me)} ended: ${a.kind === 'WorkflowFailed' ? 'failed' : 'cancelled'}` };
      }
      default: return null;
    }
  }

  sessionMove(a, d, me) {
    const root = a.entityId === this.entityId;
    const asker = this.askers.get(a.entityId) || (root ? 'app:application' : this.workflow);
    switch (a.kind) {
      case 'TurnStarted':
        return root ? { from: 'app:application', to: me, text: `The application passes the message to the ${label(me)} agent` } : null;
      case 'ModelCallFinished':
        return d.toolCalls > 0 ? { focus: me, text: `${label(me)} thinks, and chooses ${d.toolCalls === 1 ? 'a tool' : d.toolCalls + ' tools at once'}` } : null;
      case 'ToolCallStarted': return { from: me, to: d.to, text: `${label(me)} calls the tool ${d.tool}` };
      case 'OutputRejected': return { focus: me, text: `${label(me)}'s answer had the wrong shape, so it is asked again` };
      case 'AgentCallStarted':
        if (d.toSession) { this.owned.add(`session/${d.toSession}`); this.askers.set(d.toSession, me); }
        return { from: me, to: d.to, text: `${label(me)} asks another agent, ${label(d.to)}` };
      case 'TurnCompleted':
        if (root) this.done = true;
        return { from: me, to: asker, back: true, end: root, text: `${label(me)} answers ${asker === 'app:application' ? 'the customer' : label(asker)}` };
      case 'TurnFailed': case 'TurnCancelled':
        if (root) this.done = true;
        return { focus: me, bad: true, end: root, text: `${label(me)} stopped: ${d.failureKind || 'cancelled'}` };
      default: return null;
    }
  }

  inboxMove(a, d) {
    if (a.kind === 'TaskOpened') {
      this.holders.set(a.entityId, { who: d.to, from: d.from });
      // A workflow's task is told by TaskAssigned; an agent's approval is told here.
      if (!d.from || !d.from.startsWith('agent:')) return null;
      return { from: d.from, to: d.to, person: true, wait: true, text: `${label(d.from)} stops and asks ${label(d.to)} for approval` };
    }
    if (a.kind === 'TaskAssigned' && this.holders.has(a.entityId)) {
      if (d.assignee) this.holders.get(a.entityId).who = d.assignee;
      return null;
    }
    if (a.kind === 'TaskClosed') {
      const h = this.holders.get(a.entityId);
      if (!h || !h.who || /^(agent|robot):/.test(h.who)) return null;
      const to = h.from && h.from.startsWith('workflow:') && this.workflow ? this.workflow : h.from;
      return { from: h.who, to, back: true, answered: true, text: `${label(h.who)} has answered, and ${label(to)} carries on` };
    }
    return null;
  }
}
