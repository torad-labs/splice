# Parallel CI: fast, complete feedback

## Goal

For contributors, CI should finish the required verification sooner by starting independent work together, balancing JVM tests, and keeping advisory full coverage off the merge-critical path. A green `gate` must still mean every selected obligation completed on the exact candidate; main verifies the whole repository. Speed must never come from omitting affected App or test-fixture consumers.

## Scope

- Correct PR affected-project selection from declared production and test/fixture dependencies.
- Independent source, tooling, gate tests, browser, architecture, native and packaged checks.
- Up to ten JVM workers, with explicit partition ownership and complete result reconciliation.
- Independently sharded full instrumented coverage and report collection without test reruns.
- Preserve macOS, CodeQL, Docker, required check names, fork trust, main artifacts and fresh release rehearsal.
- No branch protection, version, release publication, local installation or restart changes.

## Execution and ownership

`bun tools/gate ci plan [base]` asks Gradle for the selected task graph in dry-run mode. It assigns executable verification boundaries and any otherwise-unowned terminal action, retaining the transitive inputs of every selected action. The plan records the candidate SHA and a content digest. It is not a compile-all producer.

Two jobs compile the tested commit beside the plan: `classes` every module's main and fixture classes, `test-classes` those and the tests. On a pull request both start from its last compile, or main's on its first push. A change to what every module compiles with (build logic, the version catalog, the wrapper) makes older classes useless, so the cache key starts with those files, and `save-classes` compiles main for pull requests as soon as such a change merges. On main both start from nothing, so no verdict there rests on classes from two source states. The workers and the macOS lanes take the output through Gradle's build cache and compile only what is missing. The JVM workers and `packaged` run Kotlin tests, so they wait for `test-classes`; the others start as soon as `classes` ends. The plan's dry run hands on the build plugins it compiled the same way, to `gate` too. None of the three runs a test or a check, so no verdict is shared. A release's workers compile for themselves. Until Dec 29, 2026 main's did too: a JVM worker spent 555 s there on what took a pull request's 135 s, one minute of it on a `clean` of a fresh checkout.

`ci worker <id>` runs its owned tasks and excludes verification boundaries assigned to other workers—not compiler/resource prerequisites. The collector requires those other workers' successful receipts. JVM workers receive duration-balanced whole test tasks; App, Turns and Server ordinary tests are also split by compiled top-level class. Main has ten (`JVM_SHARDS` in `tools/gate/src/ci/plan.ts`). A pull request has one per 240 measured seconds of the tests it selects (`LANE_SECONDS`), at most ten, because every worker spends about 67 s on checkout, tools and Gradle's start however few tests it runs. The worker and the collector take the shard count from the plan's own JVM workers. Each shard preserves the task's existing includes/excludes and emits its complete candidate-class set and owned subset. Specialized tasks (packaged, architecture, laws, native) retain their behavior. Seed timings come from the successful PR476 and main42019952179 profiles; unknown tasks/classes receive a deterministic fallback, never get dropped.

`ci collect <directory>` rejects wrong candidates, wrong plans, duplicate/missing workers and incomplete class-shard unions, validates report/product hashes, and reconstructs the source-relative report tree. On full main it runs the existing `verifyTestDiscovery` implementation against the checked same-run producer outputs, without repeating the test producers. Main product retention happens only after this succeeds and macOS is green. Build-logic remains an included-build obligation. The full-main release rehearsal runs independently in its own runner and joins the verdict; it publishes nothing.

Local pre-push and release entry points remain unchanged apart from the corrected CI selector used by `run --since`. Main workers refuse to run in a local checkout, which holds other builds' output. The tiny Gradle adapter integration fixture runs through the normal slot, not a direct Gradle binary.

## Pull request feedback

Target less than 15 minutes from opening a PR through the last check, including queue time. A diff confined to modules’ private Kotlin test sources checks those modules and the applicable laws. Production, shared test fixtures and mixed changes still follow the dependency graph. A changed file that a module's build script names outside its own folder (the plugin :app packages, the hub contract :integrations-mcp tests) checks that module too. Every diff that is not only docs prose runs `lawSuites`, because the tree laws read every tracked file. The plan also names the macOS lanes, from the same tested merge diff. It names the Docker lanes too: `dockerLanes` in `tools/gate/src/ci/platforms.ts` lists what cannot reach those journeys, and anything else starts them. `ci` calls `e2e-docker` with them and `gate` needs the result, so a failed journey, or one that is being run again, blocks the merge. Main's push always starts `e2e-docker` by itself. Known non-platform changes such as docs and console assets need neither OS proof; test sources select portable macOS checks, installer changes select packaged macOS and Docker, and unknown or shared runtime inputs select both platforms. A failed plan cannot excuse a missing macOS result.

On PRs the portable macOS tests run alongside packaged journeys. Docker splits fresh install, no-Java and plan-limit from the two upgrades, and both from the session scenarios (a local runtime, no Node, auto mode). On main each platform runs all scenarios together to reuse its build. `e2e-docker` runs nothing on main when the `ci` run of a pull request or of the merge queue already passed every journey on exactly the same content: that run leaves an artifact named after the workflow and the git tree, and main's `tested` job looks it up. `ci` has no such skip, because a pull request's plan never holds everything main's does. Full instrumented Kover coverage runs on main, not a second time on each PR. For a branch report, dispatch **coverage** on that branch and download `coverage-kover-report` (XML and HTML). There is no PR comment or write permission.

## Re-running CI

Use **Re-run failed jobs** while the plan and receipts are available. [GitHub keeps the outputs of jobs it does not rerun](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/re-run-workflows-and-jobs). Within the same workflow run, workers and `gate` use the attempt published by `plan`, not their own. If only `gate` failed, it can collect again without rebuilding any workers. Re-running `plan` (including **Re-run all jobs**) starts fresh even for the same commit and plan digest.

A retried worker replaces only its own `ci-receipt-<plan attempt>-<worker>`, including on failure. The [download action](https://github.com/actions/download-artifact/blob/9000827ccba6bdab643e8b6fd33ac0654aef8333/src/download-artifact.ts) selects the latest artifact per name, not the last passing one. It keeps different workers’ files separate. A failed worker or upload blocks the gate even if an older receipt still exists. Per-job artifacts (`macos-proof-<lane>`, `splice-jar`, and `release.yml`'s `accepted-release`) set `overwrite: true` so retrying `macos`, `gate`, or a full run replaces an earlier attempt's upload instead of colliding with HTTP 409.

**Re-run all jobs** if the plan or a required receipt is missing or expired. Both are retained for one day; retrying a worker does not renew the plan or other workers’ receipts. A missing plan fails the named download. A pattern download can succeed with no matches, so the collector still requires every planned receipt, including the explicit empty ones.

## Startup overhead

For contributors, the PR gate should avoid downloading history and Gradle state that its job never reads. PR planning must still select the exact changes against the base parent of the tested GitHub merge candidate, including deletions and changes from long-lived or fork branches. The planner validates the event's head SHA against the merge's second parent and selects against its actual first parent; the event's base SHA can be stale after main advances. It refuses incomplete or mismatched history. History-dependent workers retain full history. PR receipt collection uses only Bun; main still sets up Gradle and runs full test discovery. Acceptance is unchanged verification with a shorter measured hosted critical path, not an assumed timing reduction.

## Measured balancing

The latency target is a successful full-scope PR gate below ten minutes on the existing hosted runners. Balance the JVM workers with task and class durations measured on a recent full main run rather than sparse seeds. Known compiled helper classes without test results carry zero test cost but remain assigned exactly once; new classes retain a nonzero fallback. Calibration must cover every JVM-owned task and every compiled candidate of a split suite from the same run, reject incomplete inputs, and preserve all specialized suites. Measured task durations overlap under Gradle parallelism and are scheduling weights, not additive wall-time savings.

Weights go stale as suites grow: by Dec 17, 2026 `:features-server:test` took 357 s with no weight, so the planner counted the 30 s fallback and one pull request's slowest JVM worker ran 723 s against 382 s for the fastest. Refresh them from a successful full main run:

```sh
gh run download <run> -p 'ci-plan-*' -p 'ci-receipt-*-jvm-*' -p 'gate-timings-*-jvm-*' -D <artifacts>
bun tools/gate ci calibrate <artifacts>
```

`ci calibrate` refuses a pull request's plan, and refuses a run whose profiles miss any JVM-owned test task. Task weights are profile times, summed over the shards of a split suite. Class weights charge every JUnit suite, nested classes included, to its top-level class; a class a shard manifest lists without a result is a helper and weighs zero.

Current calibration: [CI run 50214274053](https://github.com/torad-labs/splice/actions/runs/50214274053), main at `1550ba39da52e588963e2c5be1dbcd5fdf36ed64`: 50 JVM test task durations and 1,789 class weights (1,114 App, 627 Turns and 53 Server manifest candidates), 932 of them zero.

## Acceptance

The selected Gradle task closure and ladder are the obligation inventory, not a copied job list. Each executable verification obligation has a designated owner. Missing, duplicate, wrong-candidate or failed required receipts refuse a green gate. Empty scope is represented explicitly. Worker failures preserve results for diagnosis and cannot be disguised as unselected work. Full coverage stays outside `gate` and runs on main or by manual dispatch.

New selection, partition and collector behaviors have failing-first tests. Hosted PR/main timing will be compared with the saved baseline (PR476 gate18m03s; main42019952179 Linux27m34s); no speedup is claimed before actual runs. All task and test counts are derived from the source/build inventory.

## PR CI budget

The **PR CI budget** job runs after a successful `gate` on the first attempt of a pull request’s `ci` workflow.
It times run creation through the end of `gate`, including planning and runner waits. It does not time the
separate Docker or CodeQL workflows. It skips reruns, which can reuse jobs from earlier attempts.
The report is advisory and runs outside the merge path, with a read-only Actions token and no PR checkout.

Check its Actions summary for a warning at 9m30s or a miss at 10m. Start with the last worker to finish,
not the sum of worker durations. Compare queue time with execution time and the longest step before
rebalancing shards. If a worker grows, move whole journeys or recalibrate test weights rather than dropping tests.
