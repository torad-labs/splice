#!/usr/bin/env bun
import { mkdir, realpath } from 'node:fs/promises';
import { dirname, join, relative, resolve } from 'node:path';
import { isDeepStrictEqual } from 'node:util';
import { comparable, readRun } from './analyze';
import { counter } from './control';
import type { JavaRuntime } from './desk';
import { requestBytes, type startUpstream } from './fixture';
import { defaults, hash, type Manifest } from './manifest';
import { run, writeVerified } from './run';
import { materialize } from './schedule';
import { serial } from './serial';
import { tails } from './summary';
import { compareWireFingerprints } from './wire-fingerprint';

type Run = Awaited<ReturnType<typeof readRun>>;
type Kind = 'gateway' | 'direct-smoke';
type Fixture = ReturnType<ReturnType<typeof startUpstream>['stats']>;
type Provenance = {
  harness_sha256: string; request_sha256: string; measured_at: string;
  java_runtimes: JavaRuntime[]; environment: { generator: { bun: string } };
};

function cohort(m: Manifest) {
  const p = m.provenance as Provenance;
  if (!/^[a-f0-9]{64}$/.test(p.harness_sha256) || p.request_sha256 !== hash(requestBytes(m)) || !p.environment.generator.bun)
    throw new Error('incompatible_run_provenance');
  return { ...comparable(m), repetitions: m.repetitions, collection: m.collection, config_revision: m.config_revision,
    harness_sha256: p.harness_sha256, request_sha256: p.request_sha256, bun: p.environment.generator.bun, java: p.java_runtimes };
}

// Runtime counters advance independently of polling. Use only samples timestamped inside the offer window.
export function allocationWindow(samples: unknown[], from: number, until: number) {
  let first: { at: number; bytes: number } | undefined, last: typeof first;
  for (const sample of samples) {
    const runtime = sample as { as_of_ms?: number; measurements?: { runtime_allocation_bytes?: number } } | null;
    const at = counter(runtime?.as_of_ms);
    if (at === null || at < from || at > until) continue;
    const bytes = counter(runtime?.measurements?.runtime_allocation_bytes);
    if (bytes === null || (last && (at < last.at || bytes < last.bytes))) return null;
    last = { at, bytes };
    first ??= last;
  }
  if (!first || !last || last.at === first.at) return null;
  const bytes = last.bytes - first.bytes, elapsed_ms = last.at - first.at;
  return { bytes, elapsed_ms, bytes_per_second: bytes * 1000 / elapsed_ms };
}

function measurements({ manifest: m, summary: s, rows, telemetry, querySummaries }: Run, kind: Kind) {
  const fixture = s.wire.fixture as Fixture;
  const reps = s.runtime_resources.repetitions;
  if (s.status !== 'complete' || !m.streaming || m.transport !== 'sse' || m.load.kind !== 'concurrency' ||
      m.load.value < 2 || !fixture || fixture.peak < 2 || fixture.http_requests !== rows.length ||
      fixture.request_body_mismatches !== 0 || reps.some((r, i) => r.repetition !== i || !r.completed) ||
      rows.some(r => r.outcome !== 'completed' || !r.terminal_correct || !r.accepted ||
        !Number.isFinite(r.scheduled_at_ms) || !Number.isFinite(r.first_content_at_ms) || !Number.isFinite(r.terminal_at_ms) ||
        r.first_content_at_ms! < r.scheduled_at_ms || r.terminal_at_ms! < r.first_content_at_ms!))
    throw new Error('incomplete_stream_measurements');

  const provenance = m.provenance as Provenance;
  if (kind === 'gateway') {
    // readRun rehashes the artifact and verifies its process/config binding for telemetry-bearing runs.
    if (m.role !== 'candidate' || m.experiment_stage !== 'steady' || !provenance.java_runtimes.length ||
        !telemetry?.points.length || telemetry.points.some(p => p.identity?.build !== m.process_build || !isDeepStrictEqual(p.identity, telemetry.points[0]?.identity)))
      throw new Error('verified_modern_gateway_runs_required');
    if (telemetry.points.some(p => p.status !== 'ok') || telemetry.intervals.length !== m.repetitions ||
        s.sink_intervals.some(i => i.value !== 0) || querySummaries?.length !== m.repetitions ||
        !querySummaries.every((value, i) => {
          const q = value as { status?: string; repetition?: number; from_ms?: number; until_ms?: number;
            coverage?: { complete?: boolean }; comparison?: { population_complete?: boolean } } | null;
          return q?.status === 'ok' && q.repetition === i && q.coverage?.complete === true &&
            q.comparison?.population_complete === true && q.from_ms === telemetry.intervals[i]?.from_ms && q.until_ms === telemetry.intervals[i]?.until_ms;
        })) throw new Error('incomplete_gateway_evidence');
    if ((s.goodput.interval_95.cv ?? Infinity) > m.budgets.maximum_baseline_cv)
      throw new Error('unstable_goodput');
  } else if (m.role !== 'direct' || m.experiment_stage !== 'calibration') throw new Error('direct_calibration_required');

  const rss = reps.flatMap(r => r.rss_end_bytes === null ? [] : [r.rss_end_bytes]);
  const windows = telemetry?.intervals.map(({ before, after, from_ms, until_ms }) =>
    allocationWindow(telemetry.points.slice(before, after + 1).map(point => point.runtime), from_ms, until_ms)) ?? [];
  const allocation = windows.length === reps.length && windows.every(w => w !== null) ? windows : null;
  const delivery = tails(rows.flatMap(r => r.phase === 'steady' ? [r.terminal_at_ms! - r.first_content_at_ms!] : []));
  return { run_id: m.run_id, measured_at: provenance.measured_at, source_commit: m.source_commit,
    artifact_sha256: m.artifact_sha256, process_build: m.process_build, version: telemetry?.points[0]?.identity?.version ?? null,
    samples: s.counts.completed, upstream_peak: fixture.peak, first_content_ms: s.first_content_ms,
    delivery_ms: s.completion_ms, first_to_terminal_ms: delivery, goodput_rps: s.goodput.interval_95,
    rss_end_bytes: rss.length === reps.length ? rss : null,
    allocation_bytes: allocation?.map(w => w.bytes) ?? null, allocation_windows: allocation,
    allocation_reason: allocation ? null : kind === 'gateway' ? 'Missing or non-monotone in-window JVM allocation counters' : 'No JVM' };
}

type Build = Pick<Manifest, 'source_commit' | 'artifact_sha256' | 'process_build'>;

export function requireDistinctBuilds(b: Build, c: Build) {
  if (b.source_commit === c.source_commit || b.artifact_sha256 === c.artifact_sha256 || b.process_build === c.process_build)
    throw new Error('distinct_gateway_builds_required');
}

export function compare(b: Run, c: Run, kind: Kind) {
  const workload = cohort(b.manifest);
  if (!isDeepStrictEqual(workload, cohort(c.manifest))) throw new Error('incompatible_workloads_or_versions');
  const baseline = measurements(b, kind), candidate = measurements(c, kind);
  if (kind === 'gateway') requireDistinctBuilds(baseline, candidate);
  if (compareWireFingerprints(b.manifest, b.rows, c.manifest, c.rows) !== 'equal') throw new Error('wire_or_content_mismatch');
  const medianDifference = (before?: number[] | null, after?: number[] | null) =>
    before?.length && after?.length ? tails(after).p50! - tails(before).p50! : null;
  return { schema_version: 1, kind, workload, baseline, candidate, capacity_claim: null,
    delta_resources: {
      median_rss_end_bytes: medianDifference(baseline.rss_end_bytes, candidate.rss_end_bytes),
      median_allocation_bytes_per_second: medianDifference(
        baseline.allocation_windows?.map(w => w.bytes_per_second), candidate.allocation_windows?.map(w => w.bytes_per_second)),
    },
    delta_ms: { first_content_p95: candidate.first_content_ms.p95! - baseline.first_content_ms.p95!,
      delivery_p95: candidate.delivery_ms.p95! - baseline.delivery_ms.p95!,
      first_to_terminal_p95: candidate.first_to_terminal_ms.p95! - baseline.first_to_terminal_ms.p95! },
    note: kind === 'gateway' ? 'Candidate minus baseline; end-to-end, not isolated gateway time. RSS snapshots are not allocations.'
      : 'Loopback controls only. No gateway, memory comparison or speed claim.' };
}

async function prepare(directory: string) {
  const root = resolve(directory);
  if (!/^\/tmp\/splice-instrumentation-[A-Za-z0-9_./-]+$/.test(root) ||
      await realpath(dirname(root)) !== join(await realpath('/tmp'), relative('/tmp', dirname(root))))
    throw new Error('new_private_task_directory_required');
  await mkdir(root, { mode: 0o700 });
  return root;
}

async function report(root: string, kind: Kind, baseline: string, candidate: string) {
  const result = compare(await readRun(baseline), await readRun(candidate), kind);
  await writeVerified(join(root, 'comparison.json'), JSON.stringify(result, null, 2) + '\n');
  return result;
}

export async function smoke(directory: string) {
  const root = await prepare(directory);
  const workload = { ...defaults(), duration_ms: 200, warmup_ms: 100, repetitions: 1, load: { kind: 'concurrency' as const, value: 4 } };
  for (const run_id of ['baseline', 'candidate']) await run({ ...workload, run_id }, join(root, run_id));
  return report(root, 'direct-smoke', join(root, 'baseline'), join(root, 'candidate'));
}

/** Two workers and 250 ms of scripted waits cap the whole warm desk at 3,200 requests.
 * The original closed-10 point overwhelmed evidence capture before its first summary. */
export function gatewayManifest(artifact: { path: string; source_commit: string; sha256: string }): Manifest {
  const base = defaults();
  return materialize({
    id: 'paired-2', cohort: 'matched', evidence: 'bounded concurrent streaming latency',
    patch: {
      load: { kind: 'concurrency', value: 2 },
      fixture: { ...base.fixture, first_wait_ms: 100, chunk_wait_ms: 50 },
      // One production checkpoint period (5 s) plus publication time, outside the measured window.
      collection: { ...base.collection, evidence_settle_ms: 6000 },
    },
  }, 'candidate', artifact);
}

async function gateway(revision: string, before: string, after: string, directory: string) {
  const root = await prepare(directory);
  const inputs: string[] = [];
  let baseline: Build | undefined;
  // Both modern jars use identical telemetry and configuration. The legacy baseline role stays pinned.
  for (const [side, jar] of [['baseline', before], ['candidate', after]] as const) {
    const path = await realpath(jar);
    const identity: Build = await Bun.file(join(dirname(path), 'identity.json')).json();
    if (baseline) requireDistinctBuilds(baseline, identity);
    else baseline = identity;
    const m = gatewayManifest({ path, source_commit: identity.source_commit, sha256: identity.artifact_sha256 });
    if (side === 'baseline' && m.source_commit !== revision) throw new Error('wrong_baseline_revision');
    m.run_id = `paired-2-${side}`;
    const input = join(root, side + '.json');
    await writeVerified(input, JSON.stringify(m, null, 2) + '\n');
    inputs.push(input);
  }
  const batch = join(root, 'batch');
  await serial(inputs, batch);
  return report(root, 'gateway', join(batch, '000/run'), join(batch, '001/run'));
}

if (import.meta.main) {
  const [mode, ...args] = process.argv.slice(2);
  try {
    if (mode === 'smoke' && args.length === 1) console.log(JSON.stringify(await smoke(args[0]!), null, 2));
    else if (mode === 'gateway' && args.length === 4)
      console.log(JSON.stringify(await gateway(args[0]!, args[1]!, args[2]!, args[3]!), null, 2));
    else throw new Error('usage: compare.ts smoke OUTPUT | gateway BASELINE_COMMIT BASELINE_JAR CANDIDATE_JAR OUTPUT');
  } catch (error) {
    console.error('No comparison:', error instanceof Error ? error.message : 'invalid_input_or_io');
    process.exitCode = 2;
  }
}
