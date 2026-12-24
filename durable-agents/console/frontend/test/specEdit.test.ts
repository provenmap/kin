// Run with `npm test` (Node's own test runner; no other tools).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { allowKind, before, idFor, insert, isSpec, kindsOf, linesTo, moveBranch, node, parseArgs, parseDuration, parseTests, patch, readValue, remove, writeArgs,
  writeDuration, writeTests, writeValue, type Spec } from '../src/specEdit.ts';

const example = () => JSON.parse(readFileSync(new URL('../../../example/src/main/resources/com/provenmap/durableagents/example/return-request.json',
  import.meta.url), 'utf8')) as Spec;
const flow = (): Spec => ({ schemaVersion: '1', id: 'f', start: 'a', nodes: [
  { id: 'a', type: 'tool', tool: 't', next: 'd', compensate: 'undo', ui: { x: 1 } },
  { id: 'd', type: 'decision', branches: [{ when: 'input.amount <= 50', next: 'b' }, { when: 'input.vip = true', next: 'c' }], otherwise: 'c' },
  { id: 'b', type: 'tool', tool: 't', next: 'c', onError: 'c' },
  { id: 'c', type: 'end' }, { id: 'undo', type: 'tool', tool: 'u' }] });
const ok = (r: ReturnType<typeof remove>) => { assert.ok('spec' in r, JSON.stringify(r)); return r.spec; };

test('a new step goes on the line it was put on, and only there', () => {
  const { spec, id } = insert(flow(), 'd', 'branch:1', 'task', 'Ask a person');
  assert.equal(id, 'ask_a_person');
  assert.deepEqual(node(spec, 'd')!.branches!.map((b) => b.next), ['b', 'ask_a_person']);
  assert.equal(node(spec, 'd')!.otherwise, 'c');
  assert.equal(node(spec, id)!.next, 'c');
});

test('a step can go before the first one', () => {
  const { spec, id } = insert(flow(), '', 'start', 'tool', 'First');
  assert.equal(spec.start, id);
  assert.equal(node(spec, id)!.next, 'a');
});

test('a parallel step brings its join and two paths', () => {
  const { spec, id } = insert(flow(), 'a', 'next', 'parallel', 'Both');
  const p = node(spec, id)!;
  assert.equal(p.paths!.length, 2);
  assert.equal(node(spec, p.join)!.type, 'join');
  assert.equal(node(spec, p.join)!.next, 'd');
  for (const x of p.paths!) assert.equal(node(spec, x)!.next, p.join);
  assert.equal(new Set(spec.nodes.map((n) => n.id)).size, spec.nodes.length);
});

test('an end stops the line; an undo step has nothing after it', () => {
  const end = insert(flow(), 'b', 'next', 'end', 'Stop');
  assert.equal(node(end.spec, end.id)!.next, undefined);
  const undo = insert(patch(flow(), 'b', { compensate: undefined }), 'b', 'compensate', 'tool', 'Take it back');
  assert.equal(node(undo.spec, 'b')!.compensate, undo.id);
  assert.equal(node(undo.spec, undo.id)!.next, undefined);
});

test('removing a step joins up what was around it', () => {
  const s = ok(remove(flow(), 'b'));
  assert.equal(node(s, 'd')!.branches![0].next, 'c');
  assert.equal(linesTo(s, 'b').length, 0);
  assert.equal(ok(remove(flow(), 'a')).start, 'd');
  assert.equal('compensate' in node(ok(remove(flow(), 'undo')), 'a')!, false);
});

test('an end that steps lead to cannot be removed', () => {
  const r = remove(flow(), 'c');
  assert.ok('problem' in r && /d and b/.test(r.problem));
});

test('removing the only step of a parallel path drops the path', () => {
  const { spec, id } = insert(flow(), 'a', 'next', 'parallel', 'Both');
  const [one, two] = node(spec, id)!.paths!;
  assert.deepEqual(node(ok(remove(spec, one)), id)!.paths, [two]);
});

test('a parallel step goes with its paths and its join', () => {
  const { spec, id } = insert(flow(), 'a', 'next', 'parallel', 'Both');
  const r = remove(spec, id);
  assert.ok('spec' in r);
  assert.equal(r.also.length, 3);
  assert.deepEqual(r.spec, flow());
  const join = node(spec, id)!.join!;
  assert.ok('problem' in remove(spec, join));
  const real = ok(remove(example(), 'prepare'));
  assert.equal(node(real, 'refund')!.next, 'pickup');
  assert.equal(node(real, 'resolve')!.next, 'pickup');
  for (const x of ['label', 'tell_customer', 'ready']) assert.equal(node(real, x), undefined);
});

test('an undo step goes with the last step it undoes, and no sooner', () => {
  assert.equal(node(ok(remove(example(), 'refund')), 'undo_refund'), undefined);
  const shared = patch(flow(), 'b', { compensate: 'undo' });
  assert.ok(node(ok(remove(shared, 'a')), 'undo'));
  assert.equal(node(ok(remove(ok(remove(shared, 'a')), 'b')), 'undo'), undefined);
});

test('a step can read the steps before it', () => {
  const ids = before(example(), 'refund').map((n) => n.id);
  assert.ok(ids.includes('classify') && ids.includes('review'));
  assert.ok(!ids.includes('refund') && !ids.includes('label'));
});

test('text that is JSON but not a spec is not drawn', () => {
  assert.ok(isSpec(example()));
  for (const x of [null, 1, [], {}, { start: 'a', nodes: {} }, { start: 'a', nodes: [null] }, { start: 'a', nodes: [{ id: 'a' }] },
    { start: 'a', nodes: [{ id: 'a', type: 'decision', branches: {} }] }, { start: 'a', nodes: [{ id: 'a', type: 'tool', next: 3 }] }]) assert.equal(isSpec(x), false);
});

test('no edit leaves a line to a step that is gone, on the real example', () => {
  const spec = example();
  for (const n of spec.nodes) {
    const r = remove(spec, n.id);
    if ('problem' in r) continue;
    assert.equal(linesTo(r.spec, n.id).length, 0, n.id);
    assert.ok(r.spec.nodes.every((x) => x.join !== n.id), n.id);
    assert.equal(r.spec.nodes.length, spec.nodes.length - 1 - r.also.length, n.id);
  }
});

test('edits keep what they do not know about, and do not change the original', () => {
  const before = flow();
  const s = patch(before, 'a', { name: 'New name' });
  assert.deepEqual(node(s, 'a')!.ui, { x: 1 });
  assert.deepEqual(before, flow());
  assert.equal(node(moveBranch(before, 'd', 1, -1), 'd')!.branches![0].when, 'input.vip = true');
  assert.deepEqual(before, flow());
});

test('conditions survive a round trip', () => {
  const spec = example();
  let seen = 0;
  for (const n of spec.nodes) for (const b of n.branches || []) {
    const t = parseTests(b.when);
    assert.ok(t, b.when);
    assert.equal(writeTests(t), b.when);
    seen++;
  }
  assert.ok(seen >= 4);
  assert.deepEqual(parseTests('input.amount <= limits.maxAmount'), [{ field: 'input.amount', op: '<=', value: 'limits.maxAmount' }]);
});

test('conditions the form cannot show are left as text', () => {
  for (const w of ["a = 1 or b = 2", '$sum(x.y) > 3', 'not(a)', 'a = b + 1', '(a = 1)', 'a = 1and b = 2', "a = 'x' & 'y'", 'a = 1 and', "a in ['x']"]) {
    assert.equal(parseTests(w), null, w);
  }
});

test('values are written the way the spec needs them', () => {
  for (const [typed, written] of [['50', '50'], ['true', 'true'], ['damaged', "'damaged'"], ['limits.maxAmount', 'limits.maxAmount'], ["it's", `"it's"`],
    ['wrong item', "'wrong item'"]]) {
    assert.equal(writeValue(typed), written);
    assert.equal(readValue(written), typed);
  }
  // The text '50' and the number 50 are different things, so the quotes stay in view.
  assert.equal(readValue("'50'"), "'50'");
  assert.equal(writeValue("'50'"), "'50'");
});

test('step inputs survive a round trip', () => {
  let seen = 0;
  for (const n of example().nodes) {
    if (typeof n.input !== 'string') continue;
    const a = parseArgs(n.input);
    assert.ok(a, n.input);
    assert.equal(writeArgs(a), n.input);
    seen++;
  }
  assert.ok(seen > 5);
  assert.deepEqual(parseArgs("{'a': $f(x, y), 'b': 'one, two', 'c': {'d': 1}}")!.map((x) => x.value), ['$f(x, y)', "'one, two'", "{'d': 1}"]);
  assert.equal(parseArgs('input.name'), null);
  assert.equal(parseArgs("{'a': 1}.a & {'b': 2}"), null);
  assert.equal(writeArgs([{ key: 'a', value: '' }]), undefined);
});

test('durations', () => {
  assert.deepEqual(parseDuration('PT2M'), { n: 2, unit: 'M' });
  assert.deepEqual(parseDuration('P1D'), { n: 1, unit: 'D' });
  assert.equal(parseDuration('PT1M30S'), null);
  assert.equal(writeDuration(3, 'D'), 'P3D');
  assert.equal(writeDuration(30, 'S'), 'PT30S');
});

test('ids are safe to read as state.<id>', () => {
  assert.equal(idFor(flow(), '2nd check!'), 'step_2nd_check');
  assert.equal(idFor(flow(), 'A'), 'a_2');
  assert.equal(idFor(flow(), '***'), 'step');
});

test('a task says every kind that may take it, because the engine reads none as people only', () => {
  assert.deepEqual(kindsOf({ capability: 'c' }), ['person']);
  assert.deepEqual(kindsOf({ capability: 'c', kinds: [] }), ['person']);
  const two = allowKind({ capability: 'c', when: 'x' }, 'robot', true);
  assert.deepEqual(two, { capability: 'c', when: 'x', kinds: ['person', 'robot'] });
  assert.deepEqual(allowKind(two, 'agent', true).kinds, ['person', 'agent', 'robot']);
  assert.deepEqual(allowKind(two, 'person', false).kinds, ['robot']);
});

test('the last kind that may take a task cannot be taken off', () => {
  const only = { capability: 'c', kinds: ['robot'] };
  assert.equal(allowKind(only, 'robot', false), only);
});
