# Compare two gateway builds under streaming load

This is a paired, descriptive experiment, **not** the historical instrumentation
budget gate. It measures what an SSE client receives from each build. Both jars
run against the same loopback fixture, with no installed daemon, provider login
or external inference traffic. Both use the current harness's `candidate` role
so telemetry and config are identical. The older `baseline` role remains pinned
to [the original study](instrumentation-2026-11-05/README.md).

## Exercise the client and comparison without jars

From the repo root with Bun, choose a new output directory under
`/tmp/splice-instrumentation-*` for each invocation:

```bash
bun tools/instrumentation-bench/compare.ts smoke /tmp/splice-instrumentation-smoke
```

This runs two **direct** four-client controls, each with 100 ms warmup and
200 ms measured time. The report says `direct-smoke`. It checks receipt and
stream handling, not gateway latency or memory.

On Dec 11, 2026, Bun 1.4.5 on Apple M1 Max (arm64, Darwin 24.6.0) measured
the same direct fixture twice. Each run reached four simultaneous streams
and completed 28 measured requests. Request SHA-256:
`0a86b6096144a194a3c979734af0d7fcf2ec0baa128ad9b97661590e7daa24bf`.
These short controls demonstrate the report format and natural timing variation.

| Direct control | First content p95 (ms) | Delivery p95 (ms) | First to terminal p95 (ms) |
| --- | ---: | ---: | ---: |
| First | 13.112 | 31.756 | 19.359 |
| Second | 12.475 | 31.635 | 19.202 |

## Freeze and compare

Use a quiet Linux host with /proc, Bun, JDK 21, and at least 64 GiB free on
the task volume for [serial desk archival](../../tools/instrumentation-bench/README.md#serial-runner).
Set `BASELINE_TREE` and `CANDIDATE_TREE` to the absolute paths of two clean
checkouts: the revision below and the combined final revision. Do not label an
uncommitted or partial build with its checkout's HEAD. If both jars already have
[trusted freeze receipts](../../tools/instrumentation-bench/README.md#identity-and-isolation),
use their paths in the comparison command and skip building.

```bash
(
  set -euo pipefail
  root=/tmp/splice-instrumentation-review
  mkdir -m 700 "$root"
  freeze() (
    cd "$1"
    test -z "$(git status --porcelain)"
    commit=$(git rev-parse HEAD)
    test "$2" != baseline || test "$commit" = 94a34ffa66e2d5612a1eca4fe8fdad075d92aa8f
    ./gradlew :app:shadowJar --max-workers=4
    test -z "$(git status --porcelain)"
    test "$(git rev-parse HEAD)" = "$commit"
    mkdir -m 700 "$root/$2"
    jar="$root/$2/app-all.jar"
    cp app/build/libs/app-all.jar "$jar"
    stamp=$(javap -constants -p -classpath "$jar" splice.app.ApplicationArtifactFingerprint |
      sed -n 's/.* VALUE = "\([a-f0-9]\{64\}\)";/\1/p')
    test "${#stamp}" = 64
    sha=$(sha256sum "$jar" | cut -d ' ' -f1)
    printf '{"source_commit":"%s","clean_source":true,"artifact_sha256":"%s","process_build":"compiled-artifact-inputs-sha256:%s","build_command":"./gradlew :app:shadowJar --max-workers=4","exit_code":0}\n' \
      "$commit" "$sha" "$stamp" > "$root/$2/identity.json"
  )
  freeze "${BASELINE_TREE:?}" baseline
  freeze "${CANDIDATE_TREE:?}" candidate
)
```

From the checkout containing this harness, run:

```bash
bun tools/instrumentation-bench/compare.ts gateway \
  94a34ffa66e2d5612a1eca4fe8fdad075d92aa8f \
  /tmp/splice-instrumentation-review/baseline/app-all.jar \
  /tmp/splice-instrumentation-review/candidate/app-all.jar \
  /tmp/splice-instrumentation-review/pair
```

The [paired-2 workload](../../tools/instrumentation-bench/compare.ts) runs
baseline then candidate on the same host, one JVM at a time. Each JVM stays
warm for five repetitions of 20 s warmup and 60 s measurement. Two concurrent
clients issue the same 1,024-byte request again after each completion. The
fixture waits 100 ms to first text and 50 ms between four text chunks. Cache
usage is scripted. **Concurrency**, not request count, is fixed. After each
measured drain, the harness allows six seconds outside the interval for the
[five-second evidence checkpoint](../../features/usage/src/main/kotlin/splice/usage/observability/PerfTelemetrySchedule.kt)
to publish. It reads the summary once, for the original interval. It rejects
incomplete evidence, missing identities, losses and unstable runs. For an order
check, repeat in reverse with the candidate SHA first and a fresh directory;
never pool the two orders silently.

### Why the pair is bounded

The original [closed-10 study point](../../tools/instrumentation-bench/schedule.ts)
is unchanged. At its 25 ms scripted wait, ten clients could offer about 32,000
requests in the first 80 s. The first baseline attempt completed 18,308 measured
requests but failed the summary query. Reproduction on the frozen baseline
identified **HTTP 409, `memory_busy`**: the [4 MiB query reservation](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryWork.kt)
could not fit in the [16 MiB shared work budget](../../integrations/storage/src/main/kotlin/splice/storage/io/PerfWorkBudget.kt).
During that attempt the aggregate sink recorded 16,194,334 bytes already
leased at a refused checkpoint. Of 233,540 evidence events including warmup,
155,444 were dropped. Neither attempt supplied a usable latency comparison.

There are independent volume limits. The [evidence store](../../features/turns/src/main/kotlin/splice/head/perf/RequestEvidenceFiles.kt)
retains 64 MiB. The [reducer](../../features/usage/src/main/kotlin/splice/usage/perf/query/reduction/PerfRequestReduction.kt)
has 3 MiB, less 160 KiB for its timeline and 32 KiB overhead. Even the
512-byte fixed charge per request alone allows at most 5,760 simultaneous
request states per reduction partition, before IDs, attempts and other
dimensions. At 18,308 requests, one of four partitions must hold at least
4,577 requests. With one 144-byte attempt apiece this would already exceed
the partition budget for lossless evidence. The new 250 ms total
scripted delay budgets 480 measured requests per query and 3,200 including
warmups across the entire warm JVM. No production limit or steady-run minimum
changed.

## Measured pair

One baseline-first run on an otherwise idle seven-core Linux host, JDK
21.0.13 and Bun 1.4.3. The baseline was `94a34ffa66e2d5612a1eca4fe8fdad075d92aa8f`;
the combined candidate was the clean build-transport snapshot
`c07a5dc16f1d05708afca5b03aca846cd9f2fc02` (tree
`57c82e2dae8ec429f9101362ec92f75c6f44217b`), not the branch HEAD. These
were the frozen application jars, not rebuilds after the benchmark changes.

| Steady measurement | Baseline | Candidate | Candidate − baseline |
|---|---:|---:|---:|
| Completed requests | 2,296 | 2,306 | +10 |
| First content p95, ms | 113.396 | 113.387 | −0.009 |
| Delivery p95, ms | 267.490 | 267.077 | −0.413 |
| First content to terminal p95, ms | 154.255 | 154.313 | +0.059 |
| Mean goodput, requests/s | 7.653 | 7.687 | +0.033 |
| Goodput CV | 1.46% | 1.39% | −0.07 pp |
| Median end RSS, bytes | 554,098,688 | 571,740,160 | +17,641,472 |
| Median estimated allocation, bytes/s | 13,785,994 | 13,541,689 | −244,306 |

All ten interval summaries had complete coverage and complete populations.
Both arms reached two concurrent upstream streams; all 30,560 and 30,680
evidence events respectively were written, with no loss or pending events at
the measured endpoints. Peak sampled evidence was 25,925,890 and 26,027,746
bytes. The receipt hashes, distinct compiled identities and matching stream
fingerprints verified. Jar SHA-256 values, in order:

- `63316b54b91aff54e8ce1f1563048b0a23909c53881474f47c3ecf7353119111`
- `1b32e7b53cf5eaadc81beb00b19529809ad09fc2b56117263ce6cff575941215`

The goodput intervals overlap (7.514–7.792 vs 7.554–7.819 requests/s). The
sub-millisecond p95 differences do not establish a speedup. This measures
light concurrent traffic with scripted delays, not saturation, the original
ten-client load, or live-provider latency. There was no reverse-order run.

## Read the result

`comparison.json` and stdout show both measured builds, common workload and
versions, counts, and candidate-minus-baseline p95 differences in milliseconds.
Positive differences mean higher latency. Warmup is excluded. For each request:

- `first_content_ms`: scheduled start to first visible content, not headers.
- `delivery_ms`: scheduled start to the terminal event, including fixture waits.
- `first_to_terminal_ms`: terminal minus first content on that request, **not**
  a subtraction of separate percentiles.

These are pooled end-to-end percentiles, not gateway self-time or statistical
proof of a change. Goodput intervals use repetitions. `rss_end_bytes` records
whole-JVM resident memory at each repetition end, not peaks or retained heap.
`allocation_windows` gives approximate all-thread JVM allocation deltas, elapsed
time and bytes/s between runtime samples **inside** each measured interval.
`delta_resources` subtracts baseline from candidate medians across repetitions,
using rates rather than totals over unequal sample spans. Unsupported, missing
or reset counters do not become zeros. Direct controls have no JVM.

The batch retains per-side manifests, raw `samples.jsonl`, observations and
digests under `batch/000/run` and `batch/001/run`. Keep both frozen jars and
receipts. Exit 2 means no comparison: inspect those files and the job logs.
Different settings or identities within a run, changed output, partial or
unstable runs, failed verification and repeated builds cannot produce a valid
pair. Exit 0 is **not** a capacity or regression-budget pass.

The seven [archived calibration rows](instrumentation-2026-11-05/calibration.json)
are all one baseline jar, with no candidate. Its concurrency-10 row has 2,948
completions, 51.88 ms completion p95 and 18.47% goodput CV, but no first-content
distribution. It cannot serve as either side of the new revision comparison.
