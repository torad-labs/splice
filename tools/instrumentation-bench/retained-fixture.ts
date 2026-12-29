import { environment } from './manifest';
import { retainedProtocol, type RetainedRun } from './retained-model';

/** A synthetic retained-state study whose every budget passes; tests change one thing and expect the verdict to notice. */
export function fixture(): RetainedRun {
  const points: RetainedRun['points'] = [];
  for (let pair = 0; pair < 5; pair++) {
    for (const mode of ['minimal', 'local'] as const) {
      for (let point = 0; point < 5; point++) {
        points.push({
          pair, mode, point,
          pid: pair * 2 + (mode === 'local' ? 2 : 1), start_ticks: '1234',
          heap: { instances: 1000, bytes: mode === 'local' ? 2 * 1024 ** 2 : 1024 ** 2, classes: 100 },
          histogram_sha256: 'e'.repeat(64), histogram_path: '', probe_ms: 20,
          disk: { aggregate: mode === 'local' ? 2000000 : 0, evidence: mode === 'local' ? 1000000 : 0, cursor: mode === 'local' ? 1000 : 0 },
          fixture: {
            mode, virtual_ms: 1000000 + point * 86400000, produced_hours: 864 + (point + 1) * 24,
            requests: (864 + (point + 1) * 24) * 60,
            observation_reserved_bytes: mode === 'local' ? 2000000 : 0, observation_limit_bytes: 16 * 1024 ** 2,
            work_leased_bytes: retainedProtocol.composition_reserved_bytes, work_limit_bytes: 16 * 1024 ** 2,
            composition_reserved_bytes: retainedProtocol.composition_reserved_bytes,
            query_count: mode === 'local' ? 2 * (point + 1) : 0, query_refused: 0,
            expected_retention_incomplete: 0, cursor_count: mode === 'local' ? point + 1 : 0,
            read_diagnostics: mode === 'local'
              ? { history_series_sizes: [3, 3], cursor_status: 'complete', cursor_issue_codes: [], cursor_returned_observations: 1, cursor_known_matching_events: 1, cursor_total_matching_events: 1, cursor_malformed_rows: 0, cursor_has_next: false, cursor_coverage_status: 'retained_snapshot', cursor_historical_completeness: 'unknown_before_retained_segments' }
              : { history_series_sizes: [], cursor_status: null, cursor_issue_codes: [], cursor_returned_observations: null, cursor_known_matching_events: null, cursor_total_matching_events: null, cursor_malformed_rows: null, cursor_has_next: null, cursor_coverage_status: null, cursor_historical_completeness: null },
            sinks: mode === 'local' ? ['accumulator', 'aggregate', 'evidence', 'coverage'].map(sink => ({ sink, failed: 0, dropped: 0, pending: 0 })) : [],
          },
        });
      }
    }
  }
  return { schema_version: 1, status: 'complete', error_class: null, manifest: { schema_version: 1, source_commit: 'a'.repeat(40), artifact_sha256: 'b'.repeat(64), artifact_path: '/tmp/splice-instrumentation-test/candidate.jar', fixture_classes_root: '/tmp/splice-instrumentation-test/classes', fixture_classes_sha256: 'c'.repeat(64), protocol: retainedProtocol }, environment: environment(), jvm: 'fixture java version', java_executable: '/fixture/java', java_sha256: 'f'.repeat(64), process_bindings: [], artifact_receipt_sha256: 'd'.repeat(64), fixture_classes: [], measured_at: '', histogram_command: '', harness_sha256: '', points };
}
