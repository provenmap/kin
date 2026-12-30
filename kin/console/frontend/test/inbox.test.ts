import { test } from 'node:test';
import assert from 'node:assert/strict';
import { decidedBy, inboxOf } from '../src/inbox.ts';

test('a task offered to a person is in their inbox, with or without a role', () => {
  assert.equal(inboxOf({ role: null, assignee: 'person:ben' }), 'ben’s inbox');
  assert.equal(inboxOf({ role: 'finance', assignee: 'person:ben' }, true), 'ben’s inbox');
});

test('a task for a role is in the role’s inbox', () => {
  assert.equal(inboxOf({ role: 'finance' }), 'finance inbox');
  assert.equal(inboxOf({ role: 'finance', assignee: null }, true), 'the finance inbox');
  assert.equal(inboxOf({}, true), 'an inbox');
});

test('deciding a task without a role needs an approver role for everything', () => {
  assert.equal(decidedBy({ role: 'finance' }), 'an approver role for the finance inbox');
  assert.equal(decidedBy({ assignee: 'person:ben' }), 'an approver role for everything');
});
