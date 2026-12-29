# Heavy local runs: what each one holds, and why

The runs below take real memory and CPU on a developer machine. For each one: the unit it works on, the peak it
reached on a run done in the normal course of work, and why it reaches that peak. The numbers were read on a
16-core machine with about 120 GB of memory on Nov 18 and 19, 2026, each from a run that was going to happen anyway,
never from a run made to measure. When your run lands far from a number here, that is a finding: find the term that
grew, and update this page.

A peak here is the memory high-water mark of the run's own processes (cgroup `memory.peak`, or what systemd logs as
"memory peak" when the unit stops), not the machine's.

## Where gradle runs

These runner settings apply to builds and to the gate commands that read the whole tree, not ordinary feature-branch
publication.

A checkout can send its Gradle runs to another machine. Name a runner command in the checkout's git config:
`git config splice.gradleRunnerLinux <command>` for Linux work, `git config splice.gradleRunnerMacos <command>` for macOS
work, and optionally `git config splice.gradleRunnerPortable <command>` for platform-agnostic work (each value may
carry leading arguments, such as `ssh build-host --` or `my-runner --platform linux --`). The command must wait for the job
and end with its status: one that queues the job and returns has judged nothing, and the gate says so. A runner runs
its trailing arguments on that platform (`<command> sh -c …`); for platform-specific work the slot verifies both the
remote OS and architecture. The runner copies the current
tree, serializes runs in its remote checkout, and needs Bun, Node and JDK 21 there, with access to the package registry
when the copied tree carries no `node_modules`. `git config splice.gradleRunnerShort <command>` names the one for short jobs (the legs a push sends and
`bun tools/gate rules`), so a shared queue can start them beside long builds. Pre-push sends the clean pushed
commit, not the live checkout. Do not put credentials in the tree you send to a build runner.

A standalone fat-jar build can use either platform (using `splice.gradleRunnerPortable` when set, else preferring this
machine's runner). Unless you choose otherwise with
`-Psplice.allPlatforms`, it packs every platform's native code-mode host. The slot streams
`app/build/libs/app-all.jar` back (base64-encoded on stdout so UTF-8 daemon transports preserve every byte) before
releasing the remote checkout and replaces the local jar only after
the build and transfer succeed. CI and checkouts that name no runner build in place. A named runner that is not on PATH is missing: nothing builds
here in its place. With a runner named,
tasks that need a local path or make an artifact the slot cannot return require an explicit `SPLICE_GRADLE_HERE=1`.

`bun tools/gate rules` and `bun tools/gate tests` judge only the files the checkout changed against `origin/main`, committed
or not, and do that here. When a changed file can turn an unchanged one red (a rule, `sgconfig.yml`, the gate itself, the
pinned packages), they read the whole tree on the runner on their own, and `--all` asks for that. The whole tree is also
what the pull request's checks read. Told to stay here with `SPLICE_GRADLE_HERE=1`, whole-tree checks take turns, one at a
time over every worktree. `bun tools/gate run`
sends its Gradle phase, its release rehearsal and, with `--since`, the direct legs that do not read the history. The two that read it, `prTitle`
and `attribution`, run here, because a runner's copy of the tree has none. A runner that
is missing or ends without a result is named, with the command that runs it here.

Checks of seconds stay on this machine: `typecheck`, `dead-ends`, `no-python` and the linters a push runs over its
changed Kotlin. `git config splice.checksGroup <command>` names a command prefix that keeps them inside a limit you set, such as
a group of processes that shares a few cores. The gate puts them there itself. `SPLICE_GRADLE_HERE=1` in front of any gate
command runs all of it here, in that group.

If a tier requires the matching platform and only the other runner is available, pre-push reports
`PRE-PUSH: SENT, GRADLE NOT RUN` and leaves that tier to the pull request's checks. A named runner's failed
connection, setup, or Gradle command fails the push; there is no local fallback. A busy runner waits for its
checkout lock.

A console-asset-only push sends Chromium, the JVM tests that read or serve the assets, and the law suites to
one runner. Either platform can judge this exact set. Install the locked Playwright browser on the runner
(`bunx --no-install playwright install --only-shell chromium` after installing the locked Bun dependencies).
A missing browser fails the push. In PR CI the browser worker installs Chromium and runs the same browser task.

Pre-push runs the direct legs that read the commit. On a checkout that names a runner, the ones that need nothing of
this machine (the ast-grep walls, the no-Python scan, the secret-scan allowlist and the module-law read) go through the
runner in one job; only a complete result from it is a verdict, so a runner that is missing, ends early or returns an
unreadable result fails the push and is named as the cause. With no runner named they run here. Pre-push names any other
direct checks it leaves to the PR
(`PRE-PUSH: SENT, n CHECK(S) NOT RUN`); Chromium travels with Gradle rather than being deferred.

## The pre-push gate

For a single new or fast-forward feature branch on the canonical Splice repository, Git checks
the exact tip's subject, history attribution, and changes affecting the secret-scan allowlist.
The hook checks that the ref still names that tip. It reports **SENT**, not a build pass.
Open or update the PR: branch publication alone does not start required PR CI. The merge
candidate gets the diff-selected source checks, compilers, tests and platform jobs there.

Pre-commit keeps the staged Kotlin checks, rule cases, module boundaries and allowlist checks. In a checkout that names a
runner it starts no JVM: ktlint and detekt judge the push's changed Kotlin files once instead, on this machine, and a finding
stops the push. There a worktree whose own gate is older than this is judged by a shared one, checked out under
`.git/splice-gate` by `bun tools/gate hook install`; every other worktree is judged by its own. Run the install again from an
updated `main` when the gate changes.
TypeScript's whole-project census runs in CI, not on each edit. For local feedback against
main, use `bun tools/gate run --since origin/main` on the committed change. The unqualified
`bun tools/gate run` is the full clean gate and release rehearsal.

Main, production and release refs, tags, other repositories, multiple updates, non-forward
updates and ambiguous history keep the scoped build gate described below. Its checks run
in a clean build tree of the pushed commit. Pushes for the same branch can queue behind
each other; independent worktrees have separate build trees.

| Leg | Unit | Peak | Why |
|---|---|---|---|
| Direct legs | Chosen by what changed: prTitle and attribution always; gateRules and noPython on matching changes; ktlint for changed Kotlin; the gate's own tests, the TypeScript typecheck and the dependency audit for a change under `tools/` | 1.1 GB for the hook and the legs it runs in its own process, with 81 s of CPU across nine legs; at most 245 MB for each Bun check it hands to a process of its own | The typecheck (13 to 33 s, by load) and the gate's tests (17 to 21 s) are the long legs and hold most of it; gateRules takes about 10 s. |
| Gradle tier | The modules the change reaches, with unit tests selected as above (`tools/gate/src/lib/test-impact.ts`), plus the law suites | 7,025 MB on a push that ran 309 `:app` test classes and the law suites (578 s); 8,973 MB for one pre-push daemon across the pushes it served on Nov 19 | Gradle runs the modules in parallel, so these JVMs overlap: the Gradle daemon (1.5 GB heap cap, about 1.4 GB resident while building), the Kotlin compile daemon (1.5 GB cap, about 1.9 GB resident), the `:app` tests in four JVMs of up to 2 GB each, and the architecture laws' JVM of up to 4 GB. |

Across 276 pushes, the Gradle tier took 514 s at the median and 1,290 s at the 90th percentile. `:app:test` ran on
204 of them, for 403 s on average: it is most of the tier whenever it runs, which is why the test-impact selector
runs only the `:app` classes a change can reach.

The pre-push tree keeps its own Gradle daemon (a marker in its JVM args makes it incompatible with the checkout's,
so the two don't stop each other), with Gradle's workers set to the idle cores, 2 to 6.

## The daemons between runs

| Process | Unit | Resident | Why |
|---|---|---|---|
| Gradle daemon, idle | One per build directory (the checkout, the pre-push tree), kept 30 minutes | 1.9 to 2.0 GB | It runs on G1 with a periodic collection, so it hands back the heap it isn't using: 805 MB committed and 241 MB used when read. The rest is code, metaspace and native memory. |
| Kotlin compile daemon, idle | One per compatible set of JVM args, shared by the builds that match it | 2.3 to 3.0 GB | With no collector named, the Kotlin Gradle plugin starts it on the Parallel collector, which never hands heap back: 1.38 GB of its 1.5 GB heap stayed committed with about 830 MB used. The gate now names G1 for it (`tools/gate/src/lib/slot.ts`). |

## Test suites

| Suite | Unit | Peak | Why |
|---|---|---|---|
| `:app:test` | The selected classes, split over four JVMs | Up to 2 GB per JVM, starting at 256 MB | 2 GB funds the 1000-stream load test's ceiling; a JVM grows toward it only when its classes need it (`build-logic/src/main/kotlin/splice.kotlin-common.gradle.kts`). |
| `:quality-architecture:test` | Every law, in one JVM, one after another | Live set over 2 GB; heap capped at 4 GB | Several laws read the whole tracked tree into memory at once (`quality/architecture/build.gradle.kts` records the GC log). Konsist keeps every declaration it hands out for the life of the JVM, so the laws now share one parse of each module (`LawScopes.kt`) instead of seven. |

## Installing a build

| Run | Unit | Peak | Why |
|---|---|---|---|
| `:app:shadowJar` in a build tree | The app and every module it packs | 1.7 GB, 79 s of CPU, 1 min 54 s | Compiled outputs come from the build cache when the pushed sha was already built, so the run is mostly packing a 205 MB jar. A cold tree compiles every module and costs far more. |
