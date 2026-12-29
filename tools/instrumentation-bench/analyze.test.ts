import { expect, test } from 'bun:test';
import { mkdir, mkdtemp, rm } from 'node:fs/promises';
import { join } from 'node:path';
import type { DeskIdentity } from './identity';
import { defaults, environment, hash, type Manifest } from './manifest';
import { initial } from './observe';
import { fixture as retainedStudy } from './retained-fixture';
import { classDigest, type RetainedRun } from './retained-model';
import type { Extras } from './summary';
import type { TelemetryPoint } from './telemetry';

const REPETITIONS = 5;
const JVM = 'fixture java version';
type Role = 'baseline' | 'candidate';
interface Change {
  manifest?: (manifest: Manifest) => void;
  extras?: (extras: Extras) => void;
  /** The repetition each steady sample belongs to. */
  samples?: number[];
}

/** Writes one synthetic role run with matching receipts: the files `run.ts analyze` reads, never measured evidence. */
async function writeRun(root: string, role: Role, change: Change = {}) {
  const directory = join(root, role);
  await mkdir(directory, { recursive: true });
  const artifact = join(directory, 'fixture.jar'), artifactBytes = `synthetic analyzer fixture: ${role}`;
  await Bun.write(artifact, artifactBytes);
  const m = defaults(), host = environment();
  Object.assign(m, { role, run_id: role, experiment_stage: 'steady', warmup_ms: 10000, duration_ms: 30000, hardware: host.hardware, os: host.os, jvm: JVM,
    source_commit: role === 'baseline' ? '45cae7f4fcc3382ebc816fdfe52296aa8ce8a045' : '1'.repeat(40), artifact_sha256: hash(artifactBytes),
    target: { kind: 'proxy', artifact_path: artifact }, config_revision: hash(`config ${role}`) });
  m.process_build = role === 'baseline' ? `source:${m.source_commit}` : `compiled-artifact-inputs-sha256:${hash('compiled inputs')}`;
  const artifactReceipt = JSON.stringify({ source_commit: m.source_commit, artifact_sha256: m.artifact_sha256, clean_source: true, ...(role === 'candidate' ? { process_build: m.process_build } : {}) });
  await Bun.write(join(directory, 'identity.json'), artifactReceipt);
  const identity: DeskIdentity = { artifact_path: artifact, source_commit: m.source_commit, artifact_sha256: m.artifact_sha256, artifact_receipt_sha256: hash(artifactReceipt),
    process_build: m.process_build, config_revision: m.config_revision, base_config_sha256: hash('base config'), raw_config_sha256: hash(`raw config ${role}`),
    pid: 123, start_ticks: '456', verification: 'linux-proc-listen-inodes', verified_at: '2026-12-29T00:00:00.000Z',
    listeners: [{ port: 40000, inode: '42', address: '0100007F' }, { port: 40001, inode: '43', address: '0100007F' }] };
  m.provenance = { harness_sha256: hash('harness'), process_identities: [identity] };
  const samples = (change.samples ?? Array.from({ length: REPETITIONS }, (_, repetition) => repetition)).map((repetition, sequence) => ({
    ...initial(sequence, repetition, 'steady', sequence * 40000), started_at_ms: sequence * 40000, first_content_at_ms: sequence * 40000 + 10, terminal_at_ms: sequence * 40000 + 20,
    accepted: true, outcome: 'completed', terminal_correct: true, bytes: 100, events: 5, tokens: 4, wire_sha256: hash(`wire ${sequence}`),
    wire_fingerprint_scheme: 'anthropic-sse-message-id-v1', wire_fingerprint_sha256: hash('canonical wire'), wire_fingerprint_valid: true,
    wire_message_id: `msg_0000000000000_${sequence + 1}`, content_sha256: hash('content'), generator_delay_ms: 0 }));
  const extras: Extras = { fixture: null, polling: { count: 0, failed: 0, bytes: 0, elapsed_ms: 0 }, partial_reason: null,
    repetitions: Array.from({ length: REPETITIONS }, (_, repetition) => ({ repetition, observed_duration_ms: 30000, drain_ms: 0, cpu_ms: 10,
      rss_start_bytes: 1, rss_end_bytes: 1, disk_start_bytes: 1, disk_end_bytes: 1 })) };
  if (role === 'candidate') extras.telemetry = telemetry(m, identity);
  change.manifest?.(m); change.extras?.(extras);
  const manifestBytes = JSON.stringify(m), sampleBytes = samples.map(row => JSON.stringify(row)).join('\n') + '\n', observationBytes = JSON.stringify(extras);
  await Bun.write(join(directory, 'manifest.json'), manifestBytes);
  await Bun.write(join(directory, 'samples.jsonl'), sampleBytes);
  await Bun.write(join(directory, 'observations.json'), observationBytes);
  await Bun.write(join(directory, 'receipt.json'), JSON.stringify({ manifest_sha256: hash(manifestBytes), samples_sha256: hash(sampleBytes), observations_sha256: hash(observationBytes), sample_count: samples.length }));
  return { directory, manifest: m };
}

/** One status reading on each side of every repetition's steady interval, with no loss and peaks inside the budgets. */
function telemetry(m: Manifest, identity: DeskIdentity): Extras['telemetry'] {
  const points: TelemetryPoint[] = [], intervals: { repetition: number; before: number; after: number; from_ms: number; until_ms: number }[] = [];
  for (let repetition = 0; repetition < REPETITIONS; repetition++) {
    const from_ms = 1_000_000 + repetition * 100_000, until_ms = from_ms + 30_000;
    intervals.push({ repetition, before: points.length, after: points.length + 1, from_ms, until_ms });
    for (const [at, value] of [[from_ms - 10, repetition * 2 + 1], [until_ms + 5, repetition * 2 + 2]] as const) points.push({
      repetition, phase: 'steady', sampled_from_ms: at, sampled_until_ms: at + 5, as_of_ms: at + 1, status: 'ok', issues: [],
      identity: { bootId: 'boot', build: m.process_build, version: '1', configRevision: 'config', schemaVersion: 1 },
      artifact_sha256: m.artifact_sha256, process_id: identity.pid, config_sha256: identity.raw_config_sha256,
      sinks: [{ sink: 'request_evidence:bench', observed: value, enqueued: value, written: value, failed: 0, dropped: 0, pending: 0, oldestPendingMs: null, lastSuccessEpochMs: at }],
      memory: { observation_reserved_bytes: 10, observation_limit_bytes: 16, work_leased_bytes: 4, work_limit_bytes: 16, owner_accounted_bytes: {} },
      disk: { aggregate: 100 }, runtime: null, exports: null, read_bytes: 100, elapsed_ms: 1 });
  }
  return { points, intervals } as unknown as Extras['telemetry'];
}

/** Writes a retained-state study of the candidate's jar as `retained.ts run` leaves it. */
async function writeStudy(root: string, candidate: Manifest, change: (run: RetainedRun) => void = () => {}) {
  const directory = join(root, 'retained'), classes = join(root, 'classes'), java = join(root, 'java');
  await Bun.write(java, 'synthetic java');
  const run = retainedStudy();
  run.fixture_classes = [];
  for (const name of ['BenchmarkRetainedFixture', 'BenchmarkRetainedOwners']) {
    const path = `splice/app/instrumentation/${name}.class`;
    await Bun.write(join(classes, path), name);
    run.fixture_classes.push({ path, sha256: hash(name) });
  }
  const artifact = candidate.target.artifact_path!;
  Object.assign(run, { java_executable: java, java_sha256: hash('synthetic java'), jvm: JVM, artifact_receipt_sha256: hash(await Bun.file(join(root, 'candidate/identity.json')).text()) });
  Object.assign(run.manifest, { source_commit: candidate.source_commit, artifact_sha256: candidate.artifact_sha256, artifact_path: artifact,
    fixture_classes_root: classes, fixture_classes_sha256: classDigest(run.fixture_classes) });
  for (const point of run.points) {
    const processRoot = join(directory, `pair-${point.pair}-${point.mode}`), text = ` 1: 1000 ${point.heap.bytes} java.lang.Object\nTotal 1000 ${point.heap.bytes}\n`;
    point.heap = { instances: 1000, bytes: point.heap.bytes, classes: 1 };
    point.histogram_path = join(processRoot, `histogram-${point.point}.txt`); point.histogram_sha256 = hash(text);
    await Bun.write(point.histogram_path, text);
    if (point.point === 0) run.process_bindings.push({ pid: point.pid, start_ticks: point.start_ticks, pair: point.pair, mode: point.mode, verification: 'spawned-child-start-ticks-exact-cmdline',
      args: [java, '-Xmx512m', `-Duser.home=${join(processRoot, 'home')}`, `-Djava.io.tmpdir=${join(processRoot, 'tmp')}`, '-cp', `${artifact}:${classes}`, 'splice.app.instrumentation.BenchmarkRetainedFixture'] });
  }
  change(run);
  const raw = JSON.stringify(run);
  await Bun.write(join(directory, 'retained.json'), raw); await Bun.write(join(directory, 'retained.sha256'), hash(raw));
  return directory;
}

async function analyzeCommand(root: string, options: { retained?: string; preload?: string } = {}) {
  const child = Bun.spawn([process.execPath, ...(options.preload ? ['--preload', options.preload] : []), join(import.meta.dir, 'run.ts'), 'analyze',
    '--baseline', join(root, 'baseline'), '--candidate', join(root, 'candidate'), ...(options.retained ? ['--retained-study', options.retained] : [])], { stdout: 'pipe', stderr: 'pipe' });
  const [exit, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
  return { exit, stderr, verdict: stdout ? JSON.parse(stdout) : null };
}

async function inTaskDirectory(work: (root: string) => Promise<void>) {
  const root = await mkdtemp('/tmp/splice-instrumentation-analyze-test-');
  try { await work(root); } finally { await rm(root, { recursive: true, force: true }); }
}

test('a manifest replaced while it is read cannot lend its digest to the one that was parsed', () => inTaskDirectory(async root => {
  await writeRun(root, 'baseline');
  const { directory } = await writeRun(root, 'candidate');
  const manifest = join(directory, 'manifest.json'), parsed = await Bun.file(manifest).text();
  await writeRun(root, 'candidate', { manifest: m => { m.run_id = 'replacement'; } });
  await Bun.write(join(root, 'replacement.json'), await Bun.file(manifest).text());
  await Bun.write(manifest, parsed);
  // Replaces the manifest just before a second open of it; the receipt already describes the replacement.
  await Bun.write(join(root, 'replace.ts'), `import { renameSync } from 'node:fs';
const open = Bun.file; let opened = 0;
Bun.file = ((path, options) => { if (path === ${JSON.stringify(manifest)} && ++opened === 2) renameSync(${JSON.stringify(join(root, 'replacement.json'))}, path); return open(path, options); }) as typeof Bun.file;
`);
  const result = await analyzeCommand(root, { preload: join(root, 'replace.ts') });
  expect(result.verdict).toBeNull();
  expect(JSON.parse(result.stderr).error_class).toBe('receipt_digest_mismatch');
}));

test('two runs that both lack a harness digest are not the same harness', () => inTaskDirectory(async root => {
  const withoutHarness = (m: Manifest) => { delete (m.provenance as { harness_sha256?: string }).harness_sha256; };
  await writeRun(root, 'baseline'); await writeRun(root, 'candidate');
  expect((await analyzeCommand(root)).verdict.reasons).toEqual([]);
  await writeRun(root, 'baseline', { manifest: withoutHarness }); await writeRun(root, 'candidate', { manifest: withoutHarness });
  const { exit, verdict } = await analyzeCommand(root);
  expect(exit).toBe(2);
  expect(verdict).toMatchObject({ status: 'invalid', reasons: ['different_harness_versions'], checks: null });
}));

test('a CPU budget passes only on a positive baseline interval measured in every repetition', () => inTaskDirectory(async root => {
  const cpu = (...values: (number | null)[]) => ({ extras: (extras: Extras) => extras.repetitions.forEach((rep, index) => { rep.cpu_ms = values[index]!; }) });
  const status = async (baseline: Change, candidate: Change) => {
    await writeRun(root, 'baseline', baseline); await writeRun(root, 'candidate', candidate);
    return (await analyzeCommand(root)).verdict.checks.cpu_per_completion;
  };
  expect(await status(cpu(10, 10, 10, 10, 10), cpu(10, 10, 10, 10, 10))).toMatchObject({ degradation_pct: 0, status: 'pass' });
  // Mean 5, but the interval's lower end is below zero.
  expect(await status(cpu(1, 1, 1, 1, 21), cpu(5, 5, 5, 5, 5))).toMatchObject({ degradation_pct: 0, status: 'inconclusive' });
  expect(await status(cpu(1, 1, 1, 1, 21), cpu(9, 9, 9, 9, 9))).toMatchObject({ status: 'fail' });
  expect(await status(cpu(10, 10, 10, 10, 10), cpu(10, 10, null, null, null))).toMatchObject({ degradation_pct: null, status: 'unavailable' });
}));

test('every repetition needs its own identity, a steady cohort and all of its arrivals', () => inTaskDirectory(async root => {
  const arrivals = { manifest: (m: Manifest) => { m.load = { kind: 'arrival_rate', value: 0.1 }; } };
  const even = [0, 0, 0, 1, 1, 1, 2, 2, 2, 3, 3, 3, 4, 4, 4];
  const reasons = async (baseline: Change, candidate: Change) => {
    await writeRun(root, 'baseline', baseline); await writeRun(root, 'candidate', candidate);
    return (await analyzeCommand(root)).verdict.reasons;
  };
  expect(await reasons({ ...arrivals, samples: even }, { ...arrivals, samples: even })).toEqual([]);
  expect(await reasons({}, { extras: extras => { extras.repetitions[4]!.repetition = 3; } })).toContain('incomplete_runs');
  expect(await reasons({}, { samples: [0, 1, 2, 3, 3] })).toContain('incomplete_runs');
  // Fifteen arrivals were planned and fifteen came, but one repetition is a slot short.
  expect(await reasons({ ...arrivals, samples: even }, { ...arrivals, samples: [0, 0, 0, 0, ...even.slice(3, 14)] })).toContain('incomplete_runs');
}));

test('a retained study passes growth only when both steady peaks were measured', () => inTaskDirectory(async root => {
  const growth = async (extras?: (extras: Extras) => void) => {
    await writeRun(root, 'baseline'); const candidate = await writeRun(root, 'candidate', { extras });
    const { verdict } = await analyzeCommand(root, { retained: await writeStudy(root, candidate.manifest) });
    expect(verdict.checks.sustained_extra_memory_disk_growth.retained_experiment.status).toBe('pass');
    return verdict.checks.sustained_extra_memory_disk_growth.status;
  };
  expect(await growth()).toBe('pass');
  expect(await growth(extras => { extras.telemetry!.points[3]!.disk.aggregate = null; })).toBe('inconclusive');
  expect(await growth(extras => { extras.telemetry!.points[3]!.memory.work_leased_bytes = null; })).toBe('inconclusive');
  expect(await growth(extras => { extras.telemetry!.points[3]!.disk.aggregate = null; extras.telemetry!.points[4]!.memory.work_leased_bytes = 40 * 1024 ** 2; })).toBe('fail');
}));

test('a retained study with malformed reads, no further queries or one shared histogram is not flat growth', () => inTaskDirectory(async root => {
  await writeRun(root, 'baseline'); const { manifest } = await writeRun(root, 'candidate');
  const locals = (run: RetainedRun) => run.points.filter(point => point.mode === 'local');
  const malformed = await analyzeCommand(root, { retained: await writeStudy(root, manifest, run => {
    delete (locals(run)[0]!.fixture.read_diagnostics as { cursor_issue_codes?: string[] }).cursor_issue_codes;
  }) });
  expect(malformed.stderr).toBe('');
  expect(malformed.verdict.checks.sustained_extra_memory_disk_growth).toMatchObject({ status: 'inconclusive',
    retained_experiment: { status: 'invalid', read_summary: { cursor_status_counts: { complete: 24 } } } });
  expect(malformed.verdict.checks.sustained_extra_memory_disk_growth.retained_experiment.reasons).toContain('retained_read_diagnostics_invalid');

  const idle = await analyzeCommand(root, { retained: await writeStudy(root, manifest, run => { for (const point of locals(run)) point.fixture.query_count = 2; }) });
  expect(idle.verdict.checks.sustained_extra_memory_disk_growth.retained_experiment).toMatchObject({ status: 'invalid', reasons: ['retained_query_count_progression_invalid'] });

  const shared = await analyzeCommand(root, { retained: await writeStudy(root, manifest, run => {
    const [first] = locals(run);
    for (const point of locals(run)) Object.assign(point, { histogram_path: first!.histogram_path, histogram_sha256: first!.histogram_sha256, heap: first!.heap });
  }) });
  expect(shared.verdict).toBeNull();
  expect(JSON.parse(shared.stderr).error_class).toBe('retained_histogram_path');
}));
