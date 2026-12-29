import { expect, test } from 'bun:test';
import { mkdir, mkdtemp, rm, symlink, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { frames, requestBytes, startUpstream } from './fixture';
import { defaults, type Manifest } from './manifest';
import type { Sample } from './observe';

async function inTaskDirectory(work: (root: string) => Promise<void>) {
  const root = await mkdtemp('/tmp/splice-instrumentation-workload-test-');
  try { await work(root); } finally { await rm(root, { recursive: true, force: true }); }
}

/** Runs `run.ts run` over the default direct manifest after [change]. */
async function runCommand(root: string, change: (m: Manifest) => void, ...flags: string[]) {
  const m = defaults(); m.warmup_ms = 0; m.duration_ms = 100; m.repetitions = 1; change(m);
  const directory = await mkdtemp(join(root, 'case-')), input = join(directory, 'manifest.json'), output = join(directory, 'run');
  await Bun.write(input, JSON.stringify(m));
  const child = Bun.spawn([process.execPath, join(import.meta.dir, 'run.ts'), 'run', '--manifest', input, '--output', output, ...flags], { stdout: 'pipe', stderr: 'pipe' });
  const [exit, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
  const samples = async (): Promise<Sample[]> => (await Bun.file(join(output, 'samples.jsonl')).text()).trim().split('\n').map(line => JSON.parse(line));
  return { exit, stdout, stderr, samples };
}

/** Evaluates [expression] over one harness module in its own process. */
async function evaluate(module: string, name: string, expression: string, env: Record<string, string | undefined> = process.env) {
  const child = Bun.spawn([process.execPath, '-e', `import { ${name} } from ${JSON.stringify(join(import.meta.dir, module))}; console.log(${expression});`], { env, stdout: 'pipe', stderr: 'pipe' });
  const [exit, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
  expect({ exit, stderr }).toEqual({ exit: 0, stderr: '' });
  return stdout.trim();
}

test('a buffered reply has one delivery time for its content and its end', () => inTaskDirectory(async root => {
  const { exit, samples } = await runCommand(root, m => { m.transport = 'http'; m.streaming = false; });
  expect(exit).toBe(0);
  const rows = await samples();
  expect(rows.length).toBeGreaterThan(0);
  for (const row of rows) { expect(row.terminal_at_ms).toBeGreaterThan(0); expect(row.first_content_at_ms).toBe(row.terminal_at_ms); }
}));

test('a slow read ends at the request timeout', () => inTaskDirectory(async root => {
  const { samples } = await runCommand(root, m => {
    m.scenario = 'slow-client'; m.generator_limits.timeout_ms = 50;
    m.fixture.first_wait_ms = 0; m.fixture.chunk_wait_ms = 0; m.fixture.slow_read_ms = 2000;
  });
  const rows = await samples();
  expect(rows.length).toBeGreaterThan(0);
  for (const row of rows) {
    expect(row).toMatchObject({ outcome: 'pending', error_class: 'request_timeout', terminal_correct: false });
    expect(row.terminal_at_ms! - row.started_at_ms!).toBeLessThan(1000);
  }
}));

test('content outside an open block is not a completed reply', async () => {
  const m = defaults(), [start, open, delta, ...rest] = frames(m), close = rest.findIndex(event => event.type === 'content_block_stop');
  const replies = { ordered: [start, open, delta, ...rest], early: [start, delta, open, ...rest], unclosed: [start, open, delta, ...rest.toSpliced(close, 1)] };
  let events: any[] = [];
  const server = Bun.serve({ hostname: '127.0.0.1', port: 0, fetch: () => new Response(events.map(event => `event: ${event.type}\ndata: ${JSON.stringify(event)}\n\n`).join('')) });
  try {
    const outcome = async (reply: any[]) => {
      events = reply;
      return evaluate('observe.ts', 'observe, initial', `(await observe(${JSON.stringify(m)}, ${JSON.stringify(server.url.origin)}, new Uint8Array(), initial(0, 0, 'steady', 0), () => 1)).outcome`);
    };
    expect(await outcome(replies.ordered)).toBe('completed');
    expect(await outcome(replies.early)).toBe('failed');
    expect(await outcome(replies.unclosed)).toBe('failed');
  } finally { await server.stop(true); }
});

test('a plan that needs more iterations than allowed, or a refusal over WebSocket, is rejected before it runs', () => inTaskDirectory(async root => {
  const planned = (change: (m: Manifest) => void) => runCommand(root, change, '--dry-run');
  const rounded = (max: number) => (m: Manifest) => { m.warmup_ms = 500; m.duration_ms = 500; m.load = { kind: 'arrival_rate', value: 1 }; m.generator_limits.max_iterations = max; };
  // Half a second at one a second is a slot in each phase.
  expect((await planned(rounded(2))).exit).toBe(0);
  expect(await planned(rounded(1))).toMatchObject({ exit: 2, stdout: '' });
  const websocket = (scenario: Manifest['scenario']) => (m: Manifest) => { m.protocol = 'responses'; m.transport = 'websocket'; m.scenario = scenario; };
  expect((await planned(websocket('reconnect'))).exit).toBe(0);
  for (const scenario of ['refusal', 'retry'] as const) {
    expect(await planned(websocket(scenario))).toMatchObject({ exit: 2, stdout: '' });
    expect((await planned(m => { m.scenario = scenario; })).exit).toBe(0);
  }
}));

test('buffered replies count toward the upstream peak', async () => {
  const m = defaults(); m.transport = 'http'; m.streaming = false; m.fixture.first_wait_ms = 300;
  const upstream = startUpstream(m), body = new TextDecoder().decode(requestBytes(m));
  try {
    const replies = await Promise.all([1, 2].map(() => fetch(`${upstream.url}/v1/messages`, { method: 'POST', body })));
    expect(replies.map(reply => reply.status)).toEqual([200, 200]);
    expect(upstream.stats()).toMatchObject({ attempts: 2, peak: 2, active: 0 });
  } finally { await upstream.stop(); }
});

test('a converted request must carry the whole history and the tools', async () => {
  const m = defaults(); m.role = 'candidate'; m.target = { kind: 'proxy' }; m.scenario = 'tool-heavy'; m.fixture.history_messages = 3;
  m.fixture.first_wait_ms = 0; m.fixture.chunk_wait_ms = 0; m.upstream = { protocol: 'responses', transport: 'websocket' };
  const [question, answer, followUp] = JSON.parse(new TextDecoder().decode(requestBytes(m))).messages;
  const input = [{ role: 'user', content: [{ type: 'input_text', text: question.content }] }, { ...answer, phase: 'final_answer' }, followUp];
  const whole = { model: 'fixture-model', stream: true, input, tools: [{ type: 'function', name: 'fixture_tool', parameters: { type: 'object' } }] };
  const upstream = startUpstream(m);
  const http = async (body: object) => { const reply = await fetch(`${upstream.url}/v1/responses`, { method: 'POST', body: JSON.stringify(body) }); await reply.arrayBuffer(); return reply.status; };
  const websocket = (body: object) => new Promise<string | number>(resolve => {
    const socket = new WebSocket(upstream.url.replace('http:', 'ws:'));
    socket.onopen = () => socket.send(JSON.stringify({ type: 'response.create', ...body }));
    socket.onmessage = event => { resolve(JSON.parse(String(event.data)).type); socket.close(); };
    socket.onclose = event => resolve(event.code);
  });
  try {
    expect(await http(whole)).toBe(200);
    expect(await http({ ...whole, input: [{ role: 'developer', content: 'x' }, ...input] })).toBe(200);
    expect(await websocket(whole)).toBe('response.created');
    for (const lost of [{ ...whole, input: [] }, { ...whole, input: input.slice(1) }, { ...whole, input: input.toReversed() }, { ...whole, tools: undefined }]) {
      expect(await http(lost)).toBe(400);
      expect(await websocket(lost)).toBe(1008);
    }
  } finally { await upstream.stop(); }
});

test.skipIf(process.platform !== 'linux')('an unknown tick rate is missing CPU, and a linked file is missing disk evidence', () => inTaskDirectory(async root => {
  const state = join(root, 'state'), tools = join(root, 'bin');
  await mkdir(state); await mkdir(tools); await Bun.write(join(state, 'row'), 'x'.repeat(100));
  await writeFile(join(tools, 'getconf'), '#!/bin/sh\nexit 1\n', { mode: 0o700 });
  const reading = async (path = process.env.PATH) => evaluate('desk.ts', 'resource', `Object.values(await resource(process.pid, ${JSON.stringify(state)})).map(value => value === null ? 'missing' : value >= 0 && value < Infinity ? 'measured' : String(value)).join()`, { ...process.env, PATH: path });
  expect(await reading()).toBe('measured,measured,measured');
  expect(await reading(tools)).toBe('missing,measured,measured');
  await symlink(join(state, 'row'), join(state, 'link'));
  expect(await reading()).toBe('measured,measured,missing');
}));

test('the serial deadline leaves room for every settlement', async () => {
  const m = defaults(); Object.assign(m, { role: 'candidate', warmup_ms: 10_000, duration_ms: 30_000, repetitions: 10 }); m.generator_limits.timeout_ms = 1000;
  const deadline = async () => Number(await evaluate('serial.ts', 'runDeadlineMs', `runDeadlineMs(${JSON.stringify(m)})`));
  expect(await deadline()).toBe(990_000);
  m.collection.evidence_settle_ms = 60_000;
  expect(await deadline()).toBe(1_590_000);
});
