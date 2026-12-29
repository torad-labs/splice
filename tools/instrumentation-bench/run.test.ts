import { expect, test } from 'bun:test';
import { mkdtemp, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { defaults, hash, type Manifest } from './manifest';

/** Runs `run.ts run` over [manifest] and returns what it printed and the receipts it left. */
async function runCommand(root: string, manifest: Manifest, preload?: string) {
  const input = join(root, 'manifest.json'), output = join(root, 'run');
  await Bun.write(input, JSON.stringify(manifest));
  const child = Bun.spawn([process.execPath, ...(preload ? ['--preload', preload] : []), join(import.meta.dir, 'run.ts'), 'run', '--manifest', input, '--output', output], { stdout: 'pipe', stderr: 'pipe' });
  try {
    const [exit, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
    expect(stderr).toBe('');
    return { exit, summary: JSON.parse(stdout), output, observations: await Bun.file(join(output, 'observations.json')).json() };
  } finally { child.kill(); }
}

/** A proxy manifest whose Java is the compiled desk fixture. */
async function deskManifest(root: string, role: 'baseline' | 'candidate'): Promise<Manifest> {
  const java = join(root, 'java'), artifact = join(root, 'fixture.jar');
  const build = Bun.spawn([process.execPath, 'build', '--compile', join(import.meta.dir, 'desk-fixture.ts'), '--outfile', java], { stdout: 'ignore', stderr: 'pipe' });
  expect({ exit: await build.exited, stderr: await new Response(build.stderr).text() }).toMatchObject({ exit: 0 });
  await Bun.write(artifact, 'synthetic artifact');
  const m = defaults();
  Object.assign(m, { role, source_commit: role === 'baseline' ? '45cae7f4fcc3382ebc816fdfe52296aa8ce8a045' : '1'.repeat(40), artifact_sha256: hash('synthetic artifact'),
    target: { kind: 'proxy', artifact_path: artifact }, java: { executable: java, sha256: hash(new Uint8Array(await Bun.file(java).arrayBuffer())) }, warmup_ms: 0, duration_ms: 100 });
  await Bun.write(join(root, 'identity.json'), JSON.stringify({ source_commit: m.source_commit, artifact_sha256: m.artifact_sha256, clean_source: true,
    ...(role === 'candidate' ? { process_build: `compiled-artifact-inputs-sha256:${hash('inputs')}` } : {}) }));
  return m;
}

async function inTaskDirectory(work: (root: string) => Promise<void>) {
  const root = await mkdtemp('/tmp/splice-instrumentation-run-test-');
  try { await work(root); } finally { await rm(root, { recursive: true, force: true }); }
}

test('closed-loop offering ends at its deadline and the late replies count as drain', () => inTaskDirectory(async root => {
  const m = defaults(); m.warmup_ms = 0; m.duration_ms = 100; m.repetitions = 1; m.fixture.first_wait_ms = 400;
  const { exit, observations } = await runCommand(root, m);
  expect(exit).toBe(0);
  const [timing] = observations.repetitions;
  expect(timing.observed_duration_ms).toBeCloseTo(100, 3);
  expect(timing.scheduling_elapsed_ms).toBeCloseTo(100, 3);
  expect(timing.drain_ms).toBeGreaterThan(250);
}));

test.skipIf(process.platform !== 'linux')('polling rests while evidence settles, and the identity scan is not drain', () => inTaskDirectory(async root => {
  const m = await deskManifest(root, 'candidate'), settle = 1000;
  m.collection.polling = { interval_ms: 10, path: '/health' }; m.collection.evidence_settle_ms = settle;
  const { output, observations } = await runCommand(root, m);
  expect(observations.repetitions).toHaveLength(5);
  expect(observations.polling.failed).toBe(0);
  const polls = (await Bun.file(join(output, 'desk-0/health.log')).text()).trim().split('\n').map(Number);
  const { points, intervals } = observations.telemetry;
  for (const [index, { after, until_ms }] of intervals.entries()) {
    const settled = points[after].sampled_from_ms;
    expect(settled - until_ms).toBeGreaterThanOrEqual(settle);
    expect(polls.filter(at => at > settled - settle + 50 && at < settled)).toEqual([]);
    const next = intervals[index + 1];
    if (next) expect(polls.some(at => at > settled && at < next.until_ms)).toBe(true);
  }
  for (const timing of observations.repetitions) // Each scan hashes the whole Java executable.
    expect(timing.until_epoch_ms - timing.from_epoch_ms - timing.observed_duration_ms - timing.drain_ms).toBeGreaterThan(5);
}), 120_000);

test.skipIf(process.platform !== 'linux')('a desk that will not stop still leaves every receipt and stops the services', () => inTaskDirectory(async root => {
  const m = await deskManifest(root, 'baseline');
  // The daemon's exit never reaches the harness, as for a process stuck in the kernel.
  await Bun.write(join(root, 'stuck.ts'), `const spawn = Bun.spawn;
Bun.spawn = ((command, options) => {
  const child = spawn(command, options);
  if (command.at(-1) !== 'daemon') return child;
  return new Proxy(child, { get(target, key) {
    if (key === 'exited') return new Promise(() => {});
    if (key === 'exitCode' || key === 'signalCode') return null;
    const value = Reflect.get(target, key, target);
    return typeof value === 'function' ? value.bind(target) : value;
  } });
}) as typeof Bun.spawn;
`);
  const { exit, summary, output, observations } = await runCommand(root, m, join(root, 'stuck.ts'));
  expect(exit).toBe(2);
  expect(summary).toMatchObject({ status: 'partial', partial_reason: 'isolated_desk_cleanup_incomplete' });
  expect(observations.repetitions).toHaveLength(5);
  expect(observations.fixture.http_requests).toBeGreaterThan(0);
  expect((await Bun.file(join(output, 'receipt.json')).json()).sample_count).toBe(observations.fixture.http_requests);
}), 120_000);
