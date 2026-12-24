// Where an open task waits: with the person it was offered to, or in the inbox of a role. A task offered to a person
// often has no role.

type Waiting = { role?: string | null; assignee?: string | null };

/** "ben’s inbox", or "finance inbox" ("the finance inbox" inside a sentence). */
export function inboxOf(t: Waiting, inSentence = false): string {
  if (t.assignee) return `${t.assignee.replace(/^person:/, '')}’s inbox`;
  if (t.role) return `${inSentence ? 'the ' : ''}${t.role} inbox`;
  return `${inSentence ? 'an ' : ''}inbox`;
}

/** Which approver role may decide the task. Only a role for everything covers a task that has no role. */
export function decidedBy(t: Waiting): string {
  return t.role ? `an approver role for the ${t.role} inbox` : 'an approver role for everything';
}
