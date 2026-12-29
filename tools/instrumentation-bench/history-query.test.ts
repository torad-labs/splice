import { expect, test } from 'bun:test';
import { mkdir, mkdtemp, rm } from 'node:fs/promises';
import { join } from 'node:path';
import type { OwnedDesk } from './control';
import { queryHistory } from './history';
import { historyStudy } from './history-result';
import { hash, type Manifest } from './manifest';
import { finalSchedule, materializeHistory } from './schedule';

const MINUTE = 60_000, WEEK = 7 * 86_400_000;
const artifact = { path: '/tmp/splice-instrumentation-history/candidate.jar', source_commit: 'a'.repeat(40), sha256: 'b'.repeat(64) };
const metrics = ['arrival_to_terminal_ms', 'arrival_to_first_meaningful_content_ms', 'queue_wait_ms'];
const bounds = [0, 1, 2, 5, 10, 20, 50, 100, 200, 250, 500, 1000, 2000, 5000, 10000, 15000, 30000, 60000, 120000, 300000, 600000];
const histogram = (count: number) => ({ count, sum: count * 3, min: 3, max: 3, bounds_ms: bounds, buckets: [...bounds.map((_, i) => i === 3 ? count : 0), 0] });
const seedCohort = { boot_id: 'benchmark-retained-fixture', build: `source:${artifact.source_commit}`, version: 'fixture-v1', boot_config_revision: 'fixture-config-v1', schema_version: 1 };

/** Runs the whole 24 h aggregate study against a loopback control server: five desks, two queries each. */
async function study(change: { series?: (each: number) => unknown[]; cohort?: object; rows?: (rows: Record<string, any>[]) => void; manifest?: (m: Manifest) => void } = {}) {
  const point = finalSchedule().points.find(p => p.history_query?.source === 'history' && p.history_query.window_ms === 86_400_000)!;
  const m = materializeHistory(point, artifact, { directory: '/tmp/splice-instrumentation-history/seed', receipt_sha256: 'c'.repeat(64), source_commit: artifact.source_commit });
  const selection = m.retained_history!, until_ms = Math.floor(Date.now() / MINUTE) * MINUTE, each = 16 * selection.query_window_ms / MINUTE;
  let pid = 0, readings = 0;
  const server = Bun.serve({ hostname: '127.0.0.1', port: 0, fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === '/api/perf/instrumentation/status') {
      const cost = { queries: ++readings, cacheMisses: readings, rowsScanned: readings, bytesScanned: readings, queryMs: readings, busy: 0, warmProjections: 0, coldProjections: readings, activeQueries: 0, historyBytes: 1, retainedBytes: 1 };
      return Response.json({ status: 'ok', process_id: pid, as_of_ms: Date.now(), schema_version: 1, source_retained_bytes_scope: 'process_shared_work_pool',
        identity: { bootId: `boot-${pid}`, build: 'build', version: '1', configRevision: 'config' }, sources: { aggregate: cost, evidence: cost } });
    }
    return Response.json({ status: 'ok', as_of_ms: Date.now(), query: { from_ms: Number(url.searchParams.get('from')), until_ms: Number(url.searchParams.get('until')), source: url.searchParams.get('source') },
      coverage: { complete: true, observed_ms: selection.query_window_ms, issues: [] }, identity_cohorts: [change.cohort ?? seedCohort],
      series: change.series?.(each) ?? [{ metrics: Object.fromEntries(metrics.map(name => [name, histogram(each)])) }] });
  } });
  try {
    const rows: Record<string, any>[] = [], identities = Array.from({ length: m.repetitions }, (_, repetition) => ({ pid: 200 + repetition, start_ticks: `${repetition + 1}` }));
    for (const [repetition, owner] of identities.entries()) {
      pid = owner.pid;
      const desk = { ...owner, identity: { start_ticks: owner.start_ticks, artifact_sha256: artifact.sha256 }, controlBase: server.url.origin, mgmtKey: '', state: '', assertIdentity: async () => {} } as unknown as OwnedDesk;
      rows.push(...await queryHistory(desk, { from_ms: until_ms - WEEK, until_ms }, selection, repetition) as Record<string, any>[]);
    }
    m.provenance = { process_identities: identities };
    change.rows?.(rows); change.manifest?.(m);
    return { rows, verdict: historyStudy(m, rows) };
  } finally { await server.stop(true); }
}

test('a history study completes on the seed identity, its fixed histograms and costs of the verified processes', async () => {
  expect((await study()).verdict).toMatchObject({ status: 'complete', reasons: [], recorded_queries: 10, completed_queries: 10 });
  expect((await study({ cohort: { ...seedCohort, build: `source:${'d'.repeat(40)}` } })).verdict.reasons).toEqual(['history_identity_cohorts_invalid']);
  expect((await study({ rows: rows => { for (const row of rows) row.identity_cohorts = [null]; } })).verdict.reasons).toEqual(['history_identity_cohorts_invalid']);
  expect((await study({ rows: rows => { for (const row of rows) row.work_cost = { status: 'observed' }; } })).verdict.reasons).toEqual(['history_work_cost_unavailable']);
  expect((await study({ rows: rows => { for (const row of rows) row.work_cost.process_id = 9; } })).verdict.reasons).toEqual(['history_work_cost_unavailable']);
  expect((await study({ manifest: m => { m.provenance = { process_identities: Array.from({ length: 5 }, (_, i) => ({ pid: 900 + i, start_ticks: '1' })) }; } })).verdict.reasons).toEqual(['history_process_binding_unverified']);
});

test('observations outside the fixed histograms never make up the expected population', async () => {
  const extra = await study({ series: each => [{ metrics: { ...Object.fromEntries(metrics.map(name => [name, histogram(each)])), unknown_metric: histogram(0) } }] });
  expect(extra.verdict.reasons).toEqual(['history_histogram_profiles_invalid']);
  const unknownOnly = await study({ series: each => [{ metrics: { unknown_metric: histogram(3 * each) } }] });
  expect(unknownOnly.rows[0]).toMatchObject({ histogram_count: 0, observed_count_matches_fixture: false });
  expect(unknownOnly.verdict.reasons).toContain('history_population_mismatch');
  const claimed = await study({ rows: rows => { for (const row of rows) row.histogram_profiles.metrics.queue_wait_ms.count = 0; } });
  expect(claimed.verdict.reasons).toEqual(['history_histogram_profiles_invalid']);
});

test('null rows and inconsistent histograms are recorded as invalid for every repetition', async () => {
  const nullRow = await study({ series: each => [null, { metrics: Object.fromEntries(metrics.map(name => [name, histogram(each)])) }] });
  expect(nullRow.rows).toHaveLength(10);
  expect(nullRow.rows[9]).toMatchObject({ repetition: 4, histogram_profiles: { valid: false, invalid_row_count: 1 } });
  for (const broken of [{ buckets: [...bounds.map(() => 0), 0] }, { min: 9, max: 2 }]) {
    const { rows, verdict } = await study({ series: each => [{ metrics: { ...Object.fromEntries(metrics.map(name => [name, histogram(each)])), queue_wait_ms: { ...histogram(each), ...broken } } }] });
    expect(rows[0]!.histogram_profiles).toMatchObject({ valid: false, metrics: { queue_wait_ms: { valid: false, count: 0 }, arrival_to_terminal_ms: { valid: true } } });
    expect(verdict.reasons).toContain('history_histogram_profiles_invalid');
  }
});

test('a seed file larger than its receipt declares is refused before it is copied', async () => {
  const root = await mkdtemp('/tmp/splice-instrumentation-seed-test-');
  try {
    const bytes = new Uint8Array(9 * 1024 ** 2), state = join(root, 'desk'), until_ms = WEEK * 10;
    await mkdir(state);
    await Bun.write(join(root, 'state/perf-evidence/coverage.json'), bytes);
    const receipt = JSON.stringify({ schema_version: 1, fixture_kind: 'production_writers_with_virtual_wall_and_elapsed_clocks', identity: { build: `source:${artifact.source_commit}` },
      files: [{ path: 'state/perf-evidence/coverage.json', bytes: 1, sha256: hash(bytes) }], coverage_certified_until_ms: until_ms, until_ms, from_ms: until_ms - WEEK });
    await Bun.write(join(root, 'fixture-receipt.json'), receipt);
    const fixture = { directory: root, receipt_sha256: hash(receipt), source_commit: artifact.source_commit };
    const install = Bun.spawn([process.execPath, '-e', `import { installHistory } from ${JSON.stringify(join(import.meta.dir, 'history.ts'))};
try { await installHistory(${JSON.stringify(fixture)}, ${JSON.stringify(state)}); } catch (error) { console.log(error.message); }`], { stdout: 'pipe', stderr: 'pipe' });
    expect((await new Response(install.stdout).text()).trim()).toBe('history_source_changed');
    expect(await Bun.file(join(state, 'perf-evidence/coverage.json')).exists()).toBe(false);
  } finally { await rm(root, { recursive: true, force: true }); }
});
