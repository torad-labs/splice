import { expect, test } from 'bun:test';
import { sourceCostDelta, type SourceCosts } from './costs';
import { fixtureHistogramProfiles } from './history';
import { initial } from './observe';
import { finalSchedule, materialize, materializeHistory } from './schedule';
import { summarize, type Extras } from './summary';

const artifact = { path: '/tmp/splice-instrumentation-history/candidate.jar', source_commit: 'a'.repeat(40), sha256: 'b'.repeat(64) };
const seed = { directory: '/tmp/splice-instrumentation-history/seed', receipt_sha256: 'c'.repeat(64), source_commit: artifact.source_commit };
const points = finalSchedule().points.filter(point => point.cohort === 'candidate-history-study');
const seedCohort = { boot_id: 'benchmark-retained-fixture', build: `source:${artifact.source_commit}`, boot_config_revision: 'fixture-config-v1', schema_version: 1 };
const bounds = [0, 1, 2, 5, 10, 20, 50, 100, 200, 250, 500, 1000, 2000, 5000, 10000, 15000, 30000, 60000, 120000, 300000, 600000];
/** The producer's three metrics, holding [total] observations between them. */
function profiles(total: number) {
  const histogram = { count: total / 3, sum: total, min: 3, max: 3, bounds_ms: bounds, buckets: bounds.map((_, i) => i === 3 ? total / 3 : 0).concat(0) };
  return fixtureHistogramProfiles({ series: [{ metrics: { arrival_to_terminal_ms: histogram, arrival_to_first_meaningful_content_ms: histogram, queue_wait_ms: histogram } }] });
}
function workCost(process_id: number) {
  const cost = { activeQueries: 0, queries: 1, cacheMisses: 1, rowsScanned: 30, bytesScanned: 400, queryMs: 10, busy: 0, warmProjections: 0, coldProjections: 1, historyBytes: 5000, retainedBytes: 6000 };
  const before: SourceCosts = { process_id, as_of_ms: 100, identity: { bootId: 'b', build: 'c', version: '1', configRevision: 'd', schemaVersion: 1 }, sources: { aggregate: cost, evidence: cost }, retained_bytes_scope: 'process_shared_work_pool' };
  return sourceCostDelta(before, { ...before, as_of_ms: 101 });
}
function fixture(point = points[0]!) {
  const m = materializeHistory(point, artifact, seed), selection = m.retained_history!;
  const window = selection.query_window_ms, evidence = selection.query_source === 'evidence', expected = (evidence ? 1 : 48) * window / 60000;
  m.provenance = { process_identities: Array.from({ length: m.repetitions }, (_, repetition) => ({ pid: 100 + repetition, start_ticks: `${1000 + repetition}` })) };
  const until = 20 * 86400000, history: Record<string, any>[] = [];
  const extras: Extras = { repetitions: [], fixture: {}, polling: { count: 0, failed: 0, bytes: 0, elapsed_ms: 0 }, partial_reason: null, history };
  const samples = Array.from({ length: m.repetitions }, (_, repetition) => {
    extras.repetitions.push({ repetition, observed_duration_ms: m.duration_ms, drain_ms: 0, cpu_ms: 10, rss_start_bytes: 1, rss_end_bytes: 1, disk_start_bytes: 1, disk_end_bytes: 1 });
    for (const first of [true, false]) history.push({ repetition, source: selection.query_source, window_ms: window, cache: first ? 'first_query_in_process' : 'repeat_query',
      cache_scope: first ? 'fresh_process_and_query_cache' : 'same_process_same_query', prior_population_queries_in_process: first ? 0 : 1,
      from_ms: until - window, until_ms: until, query_bounds_match: true, status: 'ok', error_class: null,
      population: evidence ? 'request_arrivals' : 'aggregate_histogram_observations', population_complete: true, observed_count_matches_fixture: true, count_matches_fixture: true,
      histogram_count: evidence ? null : expected, expected_histogram_count: evidence ? null : expected, observed_arrivals: evidence ? expected : null, expected_arrivals: evidence ? expected : null,
      coverage: { complete: true, observed_ms: window }, as_of_ms: until + 1, evidence_as_of_ms: until + 1, settled_until_ms: until,
      coverage_basis: 'committed_observations_as_of', event_time_final: false, work_cost: workCost(100 + repetition), histogram_profiles: evidence ? null : profiles(expected),
      identity_cohorts: [seedCohort], identity_cohort_count: 1, identity_cohorts_valid: true, identity_cohorts_truncated: false,
      binding: { process_id: 100 + repetition, start_ticks: `${1000 + repetition}`, artifact_sha256: artifact.sha256 } });
    return { ...initial(repetition, repetition, 'steady', 0), started_at_ms: 0, first_content_at_ms: 1, terminal_at_ms: 2, accepted: true, outcome: 'completed' as const, terminal_correct: true, generator_delay_ms: 0 };
  });
  return { m, samples, extras, history };
}
test('all four history preparations bind exact selectors and preserve independent complete population results', () => {
  expect(points).toHaveLength(4);
  for (const point of points) {
    const { m, samples, extras } = fixture(point);
    expect(m).toMatchObject({ repetitions: 5, cache_state: 'cold', role: 'candidate', retained_history: { ...seed, query_source: point.history_query!.source, query_window_ms: point.history_query!.window_ms } });
    const result = summarize(m, samples, extras);
    expect(result).toMatchObject({ status: 'complete', partial_reason: null, history: { requested: true, status: 'complete', recorded_queries: 10, completed_queries: 10, reasons: [] } });
  }
});
test('partial, refused, unknown and mismatched history receipts remain visible and make the overall result partial', () => {
  const changes = [
    { status: 'partial' }, { status: 'busy', error_class: 'control_http_503' }, { status: 'error', error_class: 'history_query_failed' },
    { coverage: null }, { coverage: { complete: false, observed_ms: 0 } }, { population_complete: null },
    { observed_arrivals: 1 }, { observed_count_matches_fixture: null }, { observed_count_matches_fixture: false },
    { as_of_ms: null }, { evidence_as_of_ms: null }, { settled_until_ms: null },
    { query_bounds_match: false }, { work_cost: { status: 'unavailable' } },
  ];
  for (const change of changes) {
    const { m, samples, extras, history } = fixture(points[2]!);
    Object.assign(history[0]!, change);
    const result = summarize(m, samples, extras);
    expect(result).toMatchObject({ status: 'partial', partial_reason: 'history_study_partial', history: { status: 'partial', recorded_queries: 10 } });
    expect(result.history.queries).toBe(history);
    expect(result.history.reasons.length).toBeGreaterThan(0);
  }
  const aggregate = fixture(); aggregate.history[0]!.histogram_count = 1;
  expect(summarize(aggregate.m, aggregate.samples, aggregate.extras).history.reasons).toContain('history_population_mismatch');
});
test('exact retained populations with incomplete coverage stay partial without a population-mismatch diagnostic', () => {
  for (const point of points) {
    const { m, samples, extras, history } = fixture(point);
    Object.assign(history[0]!, { status: 'partial', population_complete: false, count_matches_fixture: false,
      coverage: { complete: false, observed_ms: m.retained_history!.query_window_ms } });
    const result = summarize(m, samples, extras);
    expect(result).toMatchObject({ status: 'partial', partial_reason: 'history_study_partial', history: { status: 'partial', completed_queries: 9 } });
    expect(result.history.reasons).toContain('history_coverage_incomplete');
    expect(result.history.reasons).toContain('history_query_partial_or_failed');
    expect(result.history.reasons).not.toContain('history_population_mismatch');
  }
});
test('missing receipts and reused processes cannot complete a requested cold history study', () => {
  const absent = fixture(); absent.history.pop();
  expect(summarize(absent.m, absent.samples, absent.extras).status).toBe('partial');
  const reused = fixture(); for (const row of reused.history) row.binding = reused.history[0]!.binding;
  expect(summarize(reused.m, reused.samples, reused.extras).history.reasons).toContain('history_fresh_processes_missing_or_reused');
});
test('history-source completion requires a present, valid, non-truncated identity cohort projection', () => {
  for (const change of [
    { identity_cohorts: [], identity_cohort_count: 0 },
    { identity_cohorts_valid: false },
    { identity_cohorts_truncated: true },
    { identity_cohort_count: 2 },
  ]) {
    const point = points.find(item => item.history_query?.source === 'history')!;
    const { m, samples, extras, history } = fixture(point);
    Object.assign(history[0]!, change);
    expect(summarize(m, samples, extras)).toMatchObject({ status: 'partial', partial_reason: 'history_study_partial', history: { status: 'partial' } });
    expect(summarize(m, samples, extras).history.reasons).toContain('history_identity_cohorts_invalid');
  }
});
test('history materialization rejects unrelated prerequisites and a seed from another source', () => {
  expect(() => materialize(points[0]!, 'candidate', artifact)).toThrow('fixture_prerequisite_required');
  expect(() => materializeHistory(points[0]!, artifact, { ...seed, source_commit: 'd'.repeat(40) })).toThrow('invalid retained history fixture');
  for (const id of ['retained-state', 'native-mcp']) expect(() => materializeHistory(finalSchedule().points.find(point => point.id === id)!, artifact, seed)).toThrow('history_point_required');
});
