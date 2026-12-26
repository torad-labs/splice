import { expect, test } from 'bun:test';
import { mkdtemp, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { allocationWindow, compare, gatewayManifest, requireDistinctBuilds, smoke } from './compare';
import { readRun } from './analyze';
import { run } from './run';
import { control } from './control';

test('summary refusals retain only a known busy code, never the response text', async () => {
  let reply: unknown = {};
  const server = Bun.serve({ hostname: '127.0.0.1', port: 0, fetch: () => Response.json(reply, { status: 409 }) });
  const desk = { controlBase: server.url.origin, pid: null, identity: null, mgmtKey: '', state: '', async assertIdentity() {} };
  try {
    for (const [error, expected] of [
      [{ error: { code: 'memory_busy', reason: 'private_text' } }, 'control_http_409_memory_busy'],
      [{ coverage: { issues: [{ code: 'evidence_memory_busy' }] } }, 'control_http_409_evidence_memory_busy'],
      [{ error: { code: 'private_text' } }, 'control_http_409'],
    ] as const) {
      reply = { status: 'busy', ...error };
      await expect(control(desk, '/api/perf/summary?contract=1', { diagnoseSummary: true })).rejects.toThrow(new Error(expected));
      await expect(control(desk, '/api/perf/summary?contract=1')).rejects.toThrow(new Error('control_http_409'));
    }
  } finally { server.stop(true); }
});

test('the pair is concurrent, steady and bounded even at the scripted maximum request rate', () => {
  const input = { path: '/tmp/splice-instrumentation-test/app-all.jar', source_commit: 'a'.repeat(40), sha256: 'b'.repeat(64) };
  const m = gatewayManifest(input);
  expect(m.experiment_stage).toBe('steady');
  expect(m.load.kind).toBe('concurrency');
  expect(m.load.value).toBeGreaterThan(1);
  expect(m.repetitions).toBeGreaterThanOrEqual(5);
  const delay = m.fixture.first_wait_ms + (m.fixture.chunks - 1) * m.fixture.chunk_wait_ms;
  const perPhase = (ms: number) => m.load.value * Math.ceil(ms / delay);
  expect((perPhase(m.warmup_ms) + perPhase(m.duration_ms)) * m.repetitions).toBeLessThanOrEqual(3200);
  expect(m.collection.evidence_settle_ms).toBeGreaterThan(5000);
});

test('archived calibration points are not distinct builds, even at different loads', async () => {
  const archive = await Bun.file(join(import.meta.dir, '../../docs/benchmarks/instrumentation-2026-11-05/calibration.json')).json();
  const [one, ten] = archive.rows;
  expect(() => requireDistinctBuilds(one, ten)).toThrow('distinct_gateway_builds_required');
  expect(() => requireDistinctBuilds(one, { ...ten, source_commit: '1'.repeat(40) })).toThrow('distinct_gateway_builds_required');
});

test('allocation estimates use the runtime clock inside steady time, not polling or warmup time', () => {
  const reading = (as_of_ms: number, bytes: number | null) => ({ as_of_ms, measurements: { runtime_allocation_bytes: bytes } });
  const samples = [reading(900, 0), reading(1100, 1000), reading(1100, 1000), reading(1600, 2500), reading(2100, 6000)];
  expect(allocationWindow(samples, 1000, 2000)).toEqual({ bytes: 1500, elapsed_ms: 500, bytes_per_second: 3000 });
  expect(allocationWindow(samples, 1100, 1500)).toBeNull();
  expect(allocationWindow([reading(1000, 123), reading(2000, null)], 1000, 2000)).toBeNull();
  expect(allocationWindow([reading(1000, 1000), reading(1200, 0), reading(2000, 2000)], 1000, 2000)).toBeNull();
});

test('concurrent loopback smoke separates first output from delivery and makes no gateway claim', async () => {
  const root = await mkdtemp('/tmp/splice-instrumentation-compare-');
  try {
    const output = join(root, 'pair');
    await smoke(output);
    const report = await Bun.file(join(output, 'comparison.json')).json();
    expect(report.kind).toBe('direct-smoke');
    expect(report.workload.load.value).toBeGreaterThan(1);
    expect(report.workload.streaming).toBe(true);
    expect(report.capacity_claim).toBeNull();
    expect(report.delta_resources).toEqual({ median_rss_end_bytes: null, median_allocation_bytes_per_second: null });
    const baseline = await readRun(join(output, 'baseline'));
    const candidate = await readRun(join(output, 'candidate'));
    for (const [name, result] of [['baseline', baseline], ['candidate', candidate]] as const) {
      const rows = result.rows.filter(row => row.phase === 'steady');
      expect(rows.length).toBeGreaterThan(1);
      expect(report[name].samples).toBe(rows.length);
      expect(report[name].first_content_ms).toEqual(result.summary.first_content_ms);
      expect(report[name].delivery_ms).toEqual(result.summary.completion_ms);
      expect(report[name].delivery_ms.p50).toBeGreaterThanOrEqual(report[name].first_content_ms.p50);
      expect(report[name].rss_end_bytes).toBeNull();
      expect(report[name].allocation_bytes).toBeNull();
    }
    expect(report.delta_ms.delivery_p95).toBe(report.candidate.delivery_ms.p95 - report.baseline.delivery_ms.p95);
    expect(() => compare(baseline, candidate, 'gateway')).toThrow('verified_modern_gateway_runs_required');
    const other = join(root, 'other');
    await run({ ...candidate.manifest, seed: candidate.manifest.seed + 1 }, other);
    const changed = await readRun(other);
    expect(() => compare(baseline, changed, 'direct-smoke')).toThrow('incompatible');
    const steady = candidate.rows.find(r => r.phase === 'steady')!;
    steady.content_sha256 = '0'.repeat(64);
    expect(() => compare(baseline, candidate, 'direct-smoke')).toThrow('wire_or_content_mismatch');
    steady.outcome = 'refused';
    expect(() => compare(baseline, candidate, 'direct-smoke')).toThrow('incomplete');
  } finally { await rm(root, { recursive: true, force: true }); }
});
