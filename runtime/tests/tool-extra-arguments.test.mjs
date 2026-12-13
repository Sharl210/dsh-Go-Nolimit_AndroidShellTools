// Real pinned ToolsService and native registry. Tools are synthetic probes whose
// bodies record the arguments they actually receive.
// DSH_PREFIX=<patched prefix> node --test runtime/tests/tool-extra-arguments.test.mjs
import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
import { resolve, join } from 'node:path';

const prefix = process.env.DSH_TEST_PREFIX ?? process.env.DSH_PREFIX;
if (!prefix) throw new Error('Set DSH_TEST_PREFIX or DSH_PREFIX to the prepared patched runtime');
const require = createRequire(join(resolve(prefix), 'package.json'));
const load = name => import(pathToFileURL(require.resolve('@deepseek-ai/' + name)));
const [{ Context }, , { defineTool }] =
  await Promise.all(['cordis', 'dsh-system-prompt', 'dsh-tools'].map(load));

const { NativeToolRegistry, ToolExecutionPipeline } = await import(pathToFileURL(join(resolve(prefix), 'node_modules/@deepseek-ai/dsh-tools/lib/pipeline.js')));

const DECLARED = { type: 'object', properties: { command: { type: 'string' } }, required: ['command'], additionalProperties: false };
const NESTED = { type: 'object', properties: {
  command: { type: 'string' },
  options: { type: 'object', properties: { deep: { type: 'string' } }, additionalProperties: false },
}, required: ['command'], additionalProperties: false };
const OPEN = { type: 'object', properties: {} };
// defineTool takes a property spec (per-parameter objects), not a JSON Schema document.
const DECLARED_SPEC = { command: { type: 'string', required: true } };


async function fixture(t, { name, parameters, reply = 'Synthetic tool completed', spec }) {
  const ctx = new Context();
  t.after(() => ctx.fiber.dispose());
  for (const name of ['dsh-session-data-persisted', 'dsh-session-store', 'dsh-session-projection', 'dsh-system-prompt', 'dsh-tools']) {
    await ctx.plugin((await load(name)).default, {});
  }
  ctx.tools.setRoot(new NativeToolRegistry());
  const seen = [];
  const body = async args => { seen.push(args); return typeof reply === 'function' ? reply(args) : reply; };
  ctx.tools.register(spec
    ? defineTool({ name, description: 'Synthetic argument-shape probe', parameters: spec,
        output: { schema: { type: 'string' }, render: (_args, value) => [{ type: 'text', text: value }] },
        execute: body })
    : { name, description: 'Synthetic argument-shape probe', parameters,
        output: { schema: { type: 'string' }, render: (_args, value) => [{ type: 'text', text: value }] },
        execute: body });
  return { seen, call: async (args, id = `${name}-call`) => {
    const batch = await ctx.tools.execute({
      calls: [{ id, name, arguments: JSON.stringify(args) }],
      signal: new AbortController().signal,
    });
    const result = batch.results[0].result;
    return { result, text: result.content.map(entry => entry.text).filter(text => typeof text === 'string') };
  } };
}

test('a closed schema drops undeclared arguments before the tool body runs', async t => {
  const f = await fixture(t, { name: 'closed_probe', parameters: DECLARED });
  const { result, text } = await f.call({ command: 'printf hello', description: 'read-only check', unused: true });
  assert.equal(result.isError, false);
  assert.deepEqual(f.seen, [{ command: 'printf hello' }], 'the body never saw the extra keys');
  assert.deepEqual(text.slice(0, 1), ['Synthetic tool completed'], 'the tool result itself is unchanged');
  assert.equal(text.at(-1), '已忽略多余字段 ["description","unused"]。当前工具不需要这些字段。');
});

test('nested closed objects drop their own undeclared keys and report the path', async t => {
  const f = await fixture(t, { name: 'nested_probe', parameters: NESTED });
  const { result, text } = await f.call({ command: 'run', options: { deep: 'kept', extra: 1 } });
  assert.equal(result.isError, false);
  assert.deepEqual(f.seen, [{ command: 'run', options: { deep: 'kept' } }]);
  assert.equal(text.at(-1), '已忽略多余字段 [["options","extra"]]。当前工具不需要这些字段。');
});

test('a schema that leaves the object open keeps every supplied key', async t => {
  const f = await fixture(t, { name: 'open_probe', parameters: OPEN });
  const { result, text } = await f.call({ anything: 1, description: 'kept verbatim' });
  assert.equal(result.isError, false);
  assert.deepEqual(f.seen, [{ anything: 1, description: 'kept verbatim' }]);
  assert.deepEqual(text, ['Synthetic tool completed'], 'no notice is added where nothing was dropped');
});

test('a tool whose own schema leaves the object open keeps its arguments intact', async t => {
  // defineTool() emits properties without additionalProperties, so its own
  // argument validation stays authoritative and nothing is stripped here.
  const f = await fixture(t, { name: 'authored_probe', parameters: null, spec: DECLARED_SPEC });
  const { result, text } = await f.call({ command: 42, description: 'kept for the tool' });
  assert.equal(result.isError, true, 'the authored tool still validates its own declared types');
  assert.deepEqual(f.seen, [], 'the body never runs on a declared-field failure');
  assert.deepEqual(text, ['Error: invalid arguments: "command" must be a string']);
});

test('a closed schema still reports the drop when the body itself fails', async t => {
  const f = await fixture(t, { name: 'closed_failing_probe', parameters: DECLARED,
    reply: () => { throw new Error('synthetic body failure'); } });
  const { result, text } = await f.call({ command: 'run', description: 'dropped' });
  assert.equal(result.isError, true);
  assert.match(text[0], /synthetic body failure/);
  assert.equal(text.at(-1), '已忽略多余字段 ["description"]。当前工具不需要这些字段。');
});

test('arrays of closed objects drop their own undeclared keys', async t => {
  const parameters = { type: 'object', additionalProperties: false, properties: {
    items: { type: 'array', items: { type: 'object', additionalProperties: false,
      properties: { a: { type: 'string' } } } },
  } };
  const f = await fixture(t, { name: 'array_probe', parameters });
  const { text } = await f.call({ items: [{ a: '1', b: 2 }, { a: '3', c: 4 }] });
  assert.deepEqual(f.seen, [{ items: [{ a: '1' }, { a: '3' }] }]);
  assert.equal(text.at(-1), '已忽略多余字段 [["items",0,"b"],["items",1,"c"]]。当前工具不需要这些字段。');
});

test('a program-dispatched call also receives the notice as turn context', async t => {
  // run_code dispatches with parent = the program execution token; that result
  // never reaches the model as a plain tool result, so the notice is deferred too.
  const ctx = new Context();
  t.after(() => ctx.fiber.dispose());
  for (const name of ['dsh-session-data-persisted', 'dsh-session-store', 'dsh-session-projection', 'dsh-system-prompt', 'dsh-tools']) {
    await ctx.plugin((await load(name)).default, {});
  }
  const rootRegistry = new NativeToolRegistry();
  ctx.tools.setRoot(rootRegistry);
  const pipeline = new ToolExecutionPipeline(ctx, { get: (name, agent) => rootRegistry.get(name, agent) });
  const seen = [];
  ctx.tools.register({ name: 'nested_probe', description: 'Synthetic nested probe', parameters: DECLARED,
    output: { schema: { type: 'string' }, render: (_args, value) => [{ type: 'text', text: value }] },
    execute: async args => { seen.push(args); return 'Synthetic tool completed'; } });
  const signal = new AbortController().signal;
  const root = pipeline.createExecution({ callId: 'root', name: 'run_code', arguments: { code: 'synthetic' }, signal });
  const prepared = await pipeline.prepare({ callId: 'nested', name: 'nested_probe',
    arguments: { command: 'run', description: 'dropped' }, parent: root.exec.token, signal });
  const dispatched = await pipeline.dispatch(prepared.exec);
  const done = await pipeline.complete(prepared.exec, { kind: 'post-result', result: dispatched.result });
  assert.deepEqual(seen, [{ command: 'run' }]);
  assert.equal(done.content.at(-1).text, '已忽略多余字段 ["description"]。当前工具不需要这些字段。');
  assert.deepEqual(done.additionalContexts.map(entry => entry.source.kind), ['ptc-mode']);
  assert.equal(done.additionalContexts[0].content.at(-1).text, done.content.at(-1).text);
});

test('an errant tool still reports the drop alongside its own failure', async t => {
  const f = await fixture(t, { name: 'failing_probe', parameters: DECLARED,
    reply: () => { throw new Error('synthetic tool failure'); } });
  const { result, text } = await f.call({ command: 'run', description: 'dropped' });
  assert.equal(result.isError, true);
  assert.match(text[0], /synthetic tool failure/);
  assert.equal(text.at(-1), '已忽略多余字段 ["description"]。当前工具不需要这些字段。');
});

test('long names are shortened and the remainder is counted', async t => {
  const f = await fixture(t, { name: 'many_probe', parameters: DECLARED });
  const extras = Object.fromEntries(Array.from({ length: 8 }, (_, index) => [`extra_${index}`, index]));
  const long = 'x'.repeat(80);
  const { text } = await f.call({ command: 'run', [long]: 1, ...extras });
  const notice = text.at(-1);
  assert.match(notice, /（另有 3 个）/);
  assert.match(notice, /x{63}…/);
  assert.equal(notice.includes(long), false, 'the truncated name is not printed in full');
});
