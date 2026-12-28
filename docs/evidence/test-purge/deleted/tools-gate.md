# Deleted tests: tools-gate (107)

### tools/gate/test/attribution.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a clean history passes | **duplicate**: A clean history passes through the same scan with no offender; the human co-author case asserts exit 0 on a history the same path must pass. | attribution.test.ts > gate attribution > a human co-author passes |
| scan reads the record format the verb writes | **duplicate**: Checks scan() parsing of a log string, but the offender cases run the real verb output through scan and fail if the record format drifts. | attribution.test.ts > gate attribution > co-authored-by in an OLDER commit fails, naming its sha |

### tools/gate/test/audit.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a real advisory fails all three attempts and stays red | **duplicate**: A failing advisory's three attempts, retrying lines and final 'failed on three attempts' line are asserted again by the hung-attempt case, which checks the same retry count and last line. | audit.test.ts > gate audit > a hung attempt is killed and counts as a failure |

### tools/gate/test/catalog-scope.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| versions, libraries, plugins and bundles, each by alias | **duplicate**: Its key-list checks on the four tables are exercised by the typed-accessor and findPlugin reference cases, which resolve plugins and bundles through the same parsed catalog. | catalog-scope.test.ts > the catalog is read as the four tables Gradle reads > the changed entries are the aliases whose value differs, added or removed, and a comment changes none |
| a catalog that is not TOML is not read | **duplicate**: Its only claim, that non-TOML text parses to undefined, is reached by the broken-catalog case, which asserts a full run whose reason names TOML. | catalog-scope.test.ts > what a catalog change makes the pre-push run > a catalog the push adds, removes or breaks is every module's, and the reason says why |
| a version a library pins by version.ref selects the modules that read the library, through it | **duplicate**: The test-impact case bumps the same pinned version and asserts the reading modules are selected through the library. | test-impact.test.ts > a version a library pins runs the module that reads the library whole, and every module that depends on it, which resolves the new bytes through it |
| an entry build-logic, the root build or settings reads is every module's, and the reason says which script | **duplicate**: A build-logic-read entry forcing the full suite, naming entry and script, is asserted end to end elsewhere. | test-impact.test.ts > an entry a convention plugin every module applies reads runs the full suite, and the reason names both |
| an entry read by a script that is itself every module's input is every module's, and the reason names the script | **duplicate**: Both cases assert a full result whose reason names the every-module script; the scope-marked case covers the same path with the same reason. | catalog-scope.test.ts > the pushed paths decide whether the catalog is read at all > a build script the scope marks full reads for every module: a catalog entry only it reads runs everything |
| a push that changes the catalog is read against the base, over the build texts the caller hands in | **duplicate**: Its only extra assertion is that the texts callback ran exactly once, an internal call count; the modules outcome it checks is asserted by the narrow case of the next test. | catalog-scope.test.ts > the pushed paths decide whether the catalog is read at all > a build script the scope marks full reads for every module: a catalog entry only it reads runs everything |

### tools/gate/test/ci-coverage.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the four coverage workers own every JVM binary coverage report exactly once | **duplicate**: Measured redundant: its exactly-once ownership check is still enforced by the per-shard argument assertion, which compares each shard against the same plan reports. | ci-coverage.test.ts > each shard requests only its own instrumented binary reports without the build cache |

### tools/gate/test/ci-plan.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| new executable check cannot silently fall outside the plan | **duplicate**: Measured redundant: the generic property that a new executable task stays in the plan is already asserted across generated graphs of every size. | ci-plan.test.ts > generated task graphs retain every terminal action and use acyclic prerequisites |
| a Mac worker is refused before it runs when its installer or launcher is not the accepted one | **duplicate**: Measured redundant: the same launcher and installer mismatch is already refused by the staged-artifact checks in the receipt verification test. | ci-plan.test.ts > green workers cannot mask missing, duplicate, failed, misattributed or stale case results |

### tools/gate/test/ci-selection.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a production dependency change selects App in CI | **duplicate**: Measured redundant: a production change selecting App is already asserted by the export-engine test, which expects :app:check for a production source file. | ci-selection.test.ts > an export-engine change still runs the unfiltered App suite, and a downstream-only failure blocks the gate |

### tools/gate/test/ci-workflow.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| single-job static artifacts overwrite on rerun instead of colliding with 409 | **restates-source**: It only asserts that three workflow upload steps contain the literal overwrite: true, so it fails only when that line is edited on purpose. |  |

### tools/gate/test/commit-legs.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a leg runs when a changed path matches its commit globs, and only then | **duplicate**: Measured redundant: glob filtering is exercised end to end by the commit-leg runs, which decide refusal from matching staged paths. | commit-legs.test.ts > the commit leg > a failing leg whose glob matches no staged path is not run |
| a leg with no commit globs never runs at commit, whatever its inputs read | **duplicate**: Measured redundant: a leg with no commit globs is never selected, which the staged-path run already shows as code 0 for an unmatched failing leg. | commit-legs.test.ts > the commit leg > a failing leg whose glob matches no staged path is not run |

### tools/gate/test/configguard.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| 2. DR-115: a second doc with NO severity runs non-blocking and equally fails | **duplicate**: Measured redundant: a second document with no severity hits the same runs-non-blocking branch that case 3 asserts for a file with no top-level severity. | configguard.test.ts > the config guard > 3. DR-131: severity nested under metadata: satisfies a line count, not a parser |
| 4. DR-131: severity: error only inside a note: block scalar | **duplicate**: Measured redundant: a severity key that is not a real field is already refused by case 3, which fails under the same naive text match this case targets. | configguard.test.ts > the config guard > 3. DR-131: severity nested under metadata: satisfies a line count, not a parser |
| 8. CONTROL: a rule-test FIXTURE needs no severity, in flow style too | **duplicate**: Measured redundant: case 7 already asserts the whole real-tree guard returns no problems, which covers the rule-test fixture shape this case checks. | configguard.test.ts > the config guard > 7. CONTROL: a flow-style rule that IS a blocking error passes |

### tools/gate/test/console-browser.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a step that installs only Chromium's OS libraries does not count as installing Chromium | **duplicate**: It tests a regex helper defined in the test file, not product code. The workflow check using that helper remains. | console-browser.test.ts > each installs Playwright's Chromium before its first browser-backed step |

### tools/gate/test/e2e-sandbox-ci.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| e2e-docker.yml executes the real Claude Code drift-matrix scenario | **restates-source**: Only greps e2e-docker.yml for the literal '--scenario drift-matrix'; it goes red only when that workflow line is edited on purpose. |  |

### tools/gate/test/git-hooks.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| RED: a staged violation blocks the commit, and gradle is never asked | **duplicate**: A staged violation with a violating worktree is already refused by the same real scan in the clean-worktree case; the gradle-call check is vacuous because preCommit never receives the gate. | git-hooks.test.ts > pre-commit judges the bytes the commit holds > RED: a staged violation is refused even when the worktree holds the clean form |
| a commit with no Kotlin in it passes without running a scan | **duplicate**: A Kotlin-free commit passing is asserted again, with the linters spied on too, in the next test. | git-hooks.test.ts > pre-commit judges the bytes the commit holds > the linters are handed the staged Kotlin only, and not asked for a commit without any |
| a module file is checked by its own compile, test compile and detekt; the longest directory wins | **duplicate**: checksFor's task names are never run; only undefined matters. No module directory nests inside another, so longest-prefix is unobservable. | git-hooks.test.ts > the commit is judged by the staged bytes: a worktree that differs does not block a clean index |
| a file no module, build-logic or root script owns has no check | **duplicate**: checksFor returning undefined for an unowned file is also refused end to end by the pre-commit test for an uncovered Kotlin script. | git-hooks.test.ts > pre-commit judges the bytes the commit holds > a Kotlin file no check covers is refused, and gradle is never asked |
| exit 0 with an empty list is a clean scan | **duplicate**: Exit 0 with an empty list is exercised through the real ast-grep scan on a clean staged file, which asserts the same pass. | git-hooks.test.ts > pre-commit judges the bytes the commit holds > the commit is judged by the staged bytes: a worktree that differs does not block a clean index |
| exit 1 with a list is the findings it printed | **duplicate**: Exit 1 with a findings list is already observed as a blocked commit through the real scanner on a staged violation. | git-hooks.test.ts > pre-commit judges the bytes the commit holds > RED: a staged violation is refused even when the worktree holds the clean form |
| exit 1 with no list is a dead scanner, not a clean scan | **duplicate**: Exit 1 with no output and exit 1 with an empty list both reject a dead scanner; the empty-list case below covers the same mistake. | git-hooks.test.ts > the scanner's verdict is the match list it printed > exit 1 with an empty list is not a verdict ast-grep prints |
| RED: a violating tip blocks the push, judged by the child gate of the worktree | **duplicate**: A violating tip blocking the push with the child-gate verdict is asserted again by the test for a push whose tip is not HEAD. | git-hooks.test.ts > pre-push judges the tip > a push whose tip is not the checked-out HEAD is judged as that commit |
| GREEN: the fixed tip passes the same child gate | **duplicate**: A fixed tip passing is asserted again by the dirty-checkout test, which also expects result 0 and the pushed-sha verdict. | git-hooks.test.ts > pre-push judges the tip > a dirty file in the shared checkout does not redden the push: the commit is judged in the build tree |
| RED: a peer's commit during the judgement moves the branch, and the push is refused rather than carrying it | **duplicate**: The moved-tip refusal and the explicit push command it prints are asserted by the branch-moves-while-gradle-runs test. | git-hooks.test.ts > pre-push stops a gradle run whose push cannot pass, and records how long each push took > RED: a branch that moves while gradle runs stops it, and the push is refused as moved |
| RED: gradle starts only once all four have passed | **duplicate**: If gradle stopped waiting for those legs, the failing-leg test would see gradle asked. | git-hooks.test.ts > RED: any of the four failing fails the push, and gradle is never asked |
| a leg that reads code still runs beside gradle: gradle does not wait for it | **duplicate**: Making gradle wait for code legs turns the stop-while-running test into gradle-not-started, so it fails there. | git-hooks.test.ts > RED: a direct leg that fails stops the gradle run at once, and the verdict says so |
| the rule file and build-logic do; a catalog entry only module scripts read does not | **duplicate**: Its .editorconfig and build-logic cases are asserted end to end, and its catalog-only-module case is covered by the batched-ktlint catalog test. | git-hooks.test.ts > pre-push stops a gradle run whose push cannot pass, and records how long each push took > a change to .editorconfig, a catalog the push adds or build-logic leaves ktlint to gradle, in every module in scope |
| a catalog entry every module's build reads does, and so does a catalog nobody read | **duplicate**: A full catalog reason is asserted through the hook. The unread-catalog branch is unreachable, since judgeIn always supplies a reading when the catalog changed. | git-hooks.test.ts > a change to .editorconfig, a catalog the push adds or build-logic leaves ktlint to gradle, in every module in scope |
| a Kotlin push requests lawSuites after its checks, and gradle decides which suite runs | **duplicate**: Asserts the same calls equal [[':core:check','lawSuites']] as the one-module push test, which also runs this exact push shape. | git-hooks.test.ts > pre-push scopes the gate to the pushed diff > a one-module push runs that module's compile and check, and the public-source test |
| a new branch is compared with its merge base with origin/main | **duplicate**: Asserts only that a new branch's gradle call contains :core:check, which the one-module push test already asserts exactly. | git-hooks.test.ts > pre-push scopes the gate to the pushed diff > a one-module push runs that module's compile and check, and the public-source test |
| a plain push of new commits is judged against the branch's tip on the remote, not against main | **duplicate**: A plain push judged against the remote tip is the same baseline the force-push test asserts, with a harder case. | git-hooks.test.ts > pre-push scopes the gate to the pushed diff > a force-push that drops the remote's tip is judged against that tip, so the dropped commit's files are the push's change |
| GREEN: a direct leg that passes lets a docs-only push through | **duplicate**: Passing legs letting a push through, and the docs-only scope clause, are both asserted elsewhere. | git-hooks.test.ts > the browser travels with Gradle rather than being deferred on an offload host; also a docs push starts no gradle and says so in the verdict |
| RED: a collision's rerun skips the packaged test as the first run did | **duplicate**: A collision rerun carrying an exclusion is asserted again by the test that carries the same filters and exclusion through a rerun. | git-hooks.test.ts > pre-push runs the test classes the pushed diff reaches, and says which mode ran and why > a collision's rerun carries the same filters and the same exclusion |
| a docs-only push starts no gradle, so there is no test run to narrow | **duplicate**: A docs-only push running no gradle is asserted by the docs-only pre-push test, which also checks the verdict line. | git-hooks.test.ts > pre-push scopes the gate to the pushed diff > a docs push starts no gradle and says so in the verdict |
| a run whose every task printed its result names no rerun, and one that failed names its failure | **duplicate**: The rerun-names-nothing and rerun-names-the-failure cases are asserted through judgedRun by the collision tests that rerun only failed tasks and rerun nothing. | git-hooks.test.ts > a collision reruns the tasks once, and a second collision fails > RED: a collision reruns the tasks that failed or were never reached, not the ones that passed |
| the real EOF trace and the real results-file trace are collisions | **duplicate**: The EOF trace and results-file trace are each treated as a collision by the end-to-end collision reruns that use those same traces. | git-hooks.test.ts > a collision reruns the tasks once, and a second collision fails > a collision, then a clean rerun: pre-push passes and says so |
| a lock timeout is a collision; a compile red is not | **duplicate**: Lock timeout as collision and compile red as not are both exercised through judgedRun by the reruns-failed-tasks and compile-red-not-rerun tests. | git-hooks.test.ts > a collision reruns the tasks once, and a second collision fails > a red that is not a collision is not rerun |
| failing tasks are read by path | **duplicate**: failedTasks reading task paths is exercised on every rerun decision by the collision test that reruns only the failed task. | git-hooks.test.ts > a collision reruns the tasks once, and a second collision fails > RED: a collision reruns the tasks that failed or were never reached, not the ones that passed |

### tools/gate/test/hook.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| write clean passes | **duplicate**: It asserts a null decision for a clean Write, the same outcome the declaration-passes assertion in the sibling test already checks, and no other behaviour. | hook.test.ts > gate rules --stdin: the write-time wall > the sole declaration of the literal passes by its shape, and the same call inside the emitter file still blocks |

### tools/gate/test/jdk.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| reads the major the way gate.sh's awk/cut pipeline did | **duplicate**: It checks majorFrom string parsing, which every resolver test reaches through javaMajor; the user sees no output from it beyond the same major comparison. | jdk.test.ts > the JDK 21 resolver > otherwise the java on PATH decides, and its home comes from java.home |

### tools/gate/test/ladder-journeys.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a fixture a journey stands on selects every journey that reads it | **duplicate**: Its fixture-selection assertions are the same input-closure property the closure test enforces for every row, and the measured run showed another test failing in its place. | ladder-journeys.test.ts > a journey row's inputs cover every local file its entry points import > task |
| prose selects none of them | **duplicate**: The same prose path is already asserted to select no journey matrix; adding prose globs to other rows is not a realistic change. | prepush-scope.test.ts > the topology owner selects discovery and key placement, prose selects neither |

### tools/gate/test/landing.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| red: no runs at all | **duplicate**: An empty run list and a list with no ci run both take the same red branch, and the no-ci test already asserts that outcome. | landing.test.ts > gate landing: the install verdict > red: no ci run at all means no jar to install |

### tools/gate/test/legs-elsewhere.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a runner the checkout names but PATH lacks judges nothing, and says which setting names it | **duplicate**: The installed-hook test checks a missing runner blocks the push and names the same setting. | pre-push-e2e.test.ts > RED: a named runner that is not installed blocks the push; the walls are never skipped as sent |
| the remote shell's own error is shown as the cause, not taken for a result | **duplicate**: A runner failing before results, with its stderr shown and no pass, is asserted through the real push. | pre-push-e2e.test.ts > RED: a runner that fails before the legs run is reported as the runner's failure, not as a rule violation or a pass |
| CI and a checkout that names no runner run the legs in place | **duplicate**: Legs and Gradle share runnersFor, whose CI and no-runner cases are asserted in slot-elsewhere. | slot-elsewhere.test.ts > CI, an explicit local run and a checkout that names no runner build in place |

### tools/gate/test/lint-staged.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the version a catalog names is read from its versions table | **duplicate**: catalogVersion is only reached through stagedLinters, which the real-linter test runs, so a broken catalog read already fails there. | lint-staged.test.ts > the real linters over a mirrored file > a clean file passes both, a long line and a blank-line run are named |
| a finding line loses the mirror's directory and a summary line is not a finding | **duplicate**: The mirror-prefix stripping of a finding line is asserted by the verdict test, which compares the exact stripped line it returns. | lint-staged.test.ts > what the linters' exits come to > a findings exit with findings under the mirror is those findings |

### tools/gate/test/no-python.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| invokesPython reads the file kind: the same words are an invocation in a script and prose in a README | **duplicate**: Its invokesPython file-kind check is already exercised end to end by the .sh-versus-comment arm, which grades the same words in a script and in prose through the wall. | no-python.test.ts > the no-python wall: callers > a COMMENT quoting the wrong-runtime form -> green |

### tools/gate/test/packaged-worker.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| an app test keeps it when the build declares no packaged run to read | **duplicate**: Missing run and unreadable list both return undefined at the same testNames branch in packaged-worker.ts, so the same fallback keeps the test and the earlier test already pins it. | packaged-worker.test.ts > what the judgement cannot read keeps the packaged test > an app test keeps it when the packaged run's test list is not a list of class names |

### tools/gate/test/prepush-scope.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the scope names no test filter, whatever the push changed | **duplicate**: Measured redundant: the same scope builder emits no test filter for any path, and the app-path test already asserts no test task or --tests argument is produced. | prepush-scope.test.ts > a pushed diff scopes the gate to what it touches > an app change checks :app, and the scope names the check, never a test task of its own |
| the root build and settings check every module, and say why | **duplicate**: Root build changes check all modules through the same full-scope path the catalog test already asserts, and its why-text check repeats the catalog test's why assertion. | prepush-scope.test.ts > a pushed diff scopes the gate to what it touches > the version catalog checks ... and every module when what changed was not read |
| a row that reads a path the diff touches runs even when it needs gradle, and then gradle starts | **duplicate**: Gradle-needing legs that read the diff are selected and started by the same code path the e2e-only test asserts with the oracle leg; this one adds no distinct behaviour. | prepush-scope.test.ts > a pushed diff scopes the gate to what it touches > a tools/e2e-only diff runs the rows that read tools/e2e, including the jar leg, and no module check |

### tools/gate/test/prepush-tree.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| holds the committed bytes, not the shared checkout's uncommitted edits | **duplicate**: The hook test proves a dirty shared checkout does not affect the judged committed tree. | git-hooks.test.ts > a dirty file in the shared checkout does not redden the push: the commit is judged in the build tree |
| one push at a time: a second user waits, then is refused when the tree stays busy | **duplicate**: The linked-worktrees test asserts the same busy refusal; re-preparing after release is covered by the clean-next-push test. | prepush-tree.test.ts > linked worktrees build their pushes side by side while one worktree's own pushes still serialize |
| two linked worktrees prepare and release their trees concurrently | **duplicate**: Separate trees and locks per worktree are asserted deterministically; this timing-dependent race check pins no extra product line. | prepush-tree.test.ts > linked worktrees build their pushes side by side while one worktree's own pushes still serialize |

### tools/gate/test/raw-nul.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| passes on valid TypeScript text including escaped \u0000 | **duplicate**: Its clean-text case is src/clean.ts with escaped \u0000 in the scanned-repo test, which expects no hit on that file; that test already covers the false-positive case. | raw-nul.test.ts > raw NUL byte wall for tracked TypeScript sources > scans tracked .ts, .mts, and .cts files, reports all hits per file, and ignores untracked files |
| reports every raw 0x00 byte across multiple lines and multiple hits on the same line | **duplicate**: Multiple NUL hits on one line and across lines are asserted by the scanned-files test (src/bad.ts reports lines 1 and 2 with two hits), so this byte-offset test adds nothing. | raw-nul.test.ts > raw NUL byte wall for tracked TypeScript sources > scans tracked .ts, .mts, and .cts files, reports all hits per file, and ignores untracked files |

### tools/gate/test/rules.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| package.json's gate:rules is this verb | **restates-source**: It compares package.json's gate:rules string to the literal 'bun tools/gate rules' written in the test, so it only goes red when that line is edited on purpose. |  |
| the implicit config exists at the root, and the verb names no other | **duplicate**: The exact legs assertion already excludes --config, and a missing or renamed sgconfig.yml breaks the walls visibly. | rules.test.ts > runs the two ast-grep invocations the npm script used to spell, in order |
| prefers the pinned node_modules ast-grep, as npm's PATH does | **cannot-fail**: The assertion is existsSync(local) ? chosen : Bun.which, compared to chosen, so it passes whenever the pinned binary exists, the state of this repository. |  |

### tools/gate/test/selector.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a Kotlin file selects its module and every module that depends on it, never the ones that do not | **duplicate**: Kotlin file selection of its module and dependents is asserted by the one-module and core diff tests, which run selector.select through prePushScope. | prepush-scope.test.ts > a pushed diff scopes the gate to what it touches > a one-module diff checks that module and the modules that depend on it, and not a row whose inputs miss it |
| prose no law reads selects no module and counts as docs-only; prose a law reads does not | **duplicate**: Docs-only detection and the no-gradle outcome for prose no law reads are asserted by the prepush-scope docs-only test, which goes through the same selector flag. | prepush-scope.test.ts > a pushed diff scopes the gate to what it touches > a docs-only diff starts no gradle and runs only a row that judges the push itself |
| a tools-only change selects no gradle module | **duplicate**: A non-module tools path selecting no gradle module is the same selector rule the tools/e2e-only test asserts with no module check. | prepush-scope.test.ts > a pushed diff scopes the gate to what it touches > a tools/e2e-only diff runs the rows that read tools/e2e, including the jar leg, and no module check |

### tools/gate/test/sentinel.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the path is outside the worktree — a marker inside it would fail the gate's own precondition | **restates-source**: Asserts the default sentinel path ends in the literal splice/gate-run.lock and lacks a fake acme string; it never checks the path is outside any worktree, so only a literal edit reddens it. |  |
| FREE when nothing holds it — the control, without which every HELD below is vacuous | **duplicate**: Its FREE control is repeated as the first assertion of the HELD test, which fails for the same mistake and adds nothing else. | sentinel.test.ts > the gate run sentinel > HELD while a run is open, and the open run is named |
| the fd does not leak to spawned children — a Gradle daemon must not pin it forever | **duplicate**: It exercises Bun's spawn descriptor handling with its own child; no realistic sentinel.ts change turns it red. Nearest survivor covers lock release. | sentinel.test.ts > a SIGKILLed run releases it — staleness is inexpressible, not merely detectable |

### tools/gate/test/slot-elsewhere.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| passes tasks and arguments to the matching runner and returns the check's own status | **duplicate**: Exit-status passthrough from the remote runner is already asserted for 64, 75 and 255 in the transport-failure test and for 4 in the multi-word runner test. | slot-elsewhere.test.ts > Gradle on another machine > only an absent platform runner leaves a native tier unrun; a transport failure is not a pass |
| does not run a native check on a different platform, even if the runner answers | **duplicate**: Refusing a native check on a wrong platform is the same uname gate the ARM test already asserts by refusing x86_64. | slot-elsewhere.test.ts > Gradle on another machine > native Linux ARM slots accept uname aarch64 and refuse x86_64 |
| a portable jar can return from the other platform, with no build logs in its bytes | **duplicate**: The returned-jar byte check with the other platform is a strict subset of the test that also builds a JVM check beside it and asserts the same bytes. | slot-elsewhere.test.ts > Gradle on another machine > a portable jar built alongside a JVM check includes the caller's platform |

### tools/gate/test/slot.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the lock is the project directory's own: beside the checkout's build root | **duplicate**: Asserts the same lockPath derivation beside the build root that the checkout-and-worktree test asserts on a real scratch repository. | slot.test.ts > the gradle slot > a checkout and a worktree of it take a lock each, and GRADLE_SLOT_LOCK still overrides either |
| each build tree takes its own lock, so neither a push nor a local gate blocks the checkout's builders | **duplicate**: Pre-push and gate trees are build roots under .git, so lockPath distinctness is already asserted by the checkout-and-worktree lock test. | slot.test.ts > the gradle slot > a checkout and a worktree of it take a lock each, and GRADLE_SLOT_LOCK still overrides either |
| GRADLE_SLOT_LOCK overrides it, as in the script | **duplicate**: Its GRADLE_SLOT_LOCK override assertion is repeated verbatim in the checkout-and-worktree test and the environment-settings test. | slot.test.ts > the gradle slot > a checkout and a worktree of it take a lock each, and GRADLE_SLOT_LOCK still overrides either |
| a local run lets Gradle download a dependency file its cache cleanup removed, as CI does | **duplicate**: The no-offline check on the local argv is repeated in the admitted-run wrapper test, and the exact-argv CI test would also catch an added --offline flag. | slot.test.ts > the gradle slot > the host keeps its lock while the gradlew-named wrapper preserves every argument (V4-426) |
| ...and the other direction: while this CLI holds it, the shell's flock cannot | **duplicate**: The V4-426 cases probe flock -n from inside gradlew and require BUSY while the CLI holds the slot. | slot.test.ts > unsupported buildgate preserves today's argv, holder and pre-flock (V4-426) |
| buildgate wraps gradle when PATH has it, and is skipped when it does not | **duplicate**: Its fake buildgate marker only checks PATH detection, which the absent-buildgate legacy arm and the wrapped joint arms already exercise with the real argv. | slot.test.ts > the gradle slot > buildgate preserves today's argv, holder and pre-flock for the absent mode (V4-426) |
| `a parent-only ${signal} ends the wrapper with ${status}, long before the child would finish` | **duplicate**: A parent-only signal is already asserted for exit status and child death in the process-group test, and holder removal after exit in the kept-until-gone test. | slot.test.ts > the gradle slot > a SIGTERM to the wrapper takes the build's whole process group with it, and the slot is not freed before |
| a worktree's build runs beside the checkout's: neither waits for the other's slot | **duplicate**: Two real wrappers only prove the lock paths differ, which the lockPath test asserts directly; the 20 s runtime arm adds no separate failure mode. | slot.test.ts > the gradle slot > a checkout and a worktree of it take a lock each, and GRADLE_SLOT_LOCK still overrides either |

### tools/gate/test/status.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a plain exit code passes through | **duplicate**: Plain exit status passthrough is asserted through real children. | astgrep.test.ts > an ordinary exit status still propagates unchanged |
| a child killed by a named signal reports 128 + its number, as bash does | **duplicate**: Real children killed by TERM and INT are asserted to report 143 and 130 through exitStatusOf. | astgrep.test.ts > a child killed by SIGTERM propagates 143 (and the SIGINT 130 case) |

### tools/gate/test/test-impact.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a changed class selects the tests that reach it, in its own module and in others, and no other test | **duplicate**: Asserts the same narrowing as the test it duplicates: a changed Money selects only its own and dependent tests; the Clock test already checks exact per-module shapes. | test-impact.test.ts > the tests a change reaches > a test that names a changed class from another module's tests is selected, though its module's code never names it |
| a changed test file selects its own classes | **duplicate**: Its only claim, that a changed test file selects its own class, is checked by the generated-push property over 400 seeds, which edits test sources and requires changed test classes to run. | test-impact.test.ts > the selection skips no test the change can affect > over generated repositories and pushes, every test class the change reaches in a checked module runs, and every checked module's tests compile |
| a class named in a string literal is a reference, and one named only in a comment is not | **duplicate**: Checks that string references count and comment mentions do not, which the tokens scan test asserts directly on the same scanner, with the same comment-versus-string split. | test-impact.test.ts > the scan of one source > tokens: names in code and in strings, through templates and raw strings, and none from comments |
| a changed golden runs its module whole | **duplicate**: A changed golden must run its module whole; the generated push edits test resources and fails if the module is narrowed past a reached test, so this single-case check adds nothing. | test-impact.test.ts > the selection skips no test the change can affect > over generated repositories and pushes, every test class the change reaches in a checked module runs, and every checked module's tests compile |
| a changed source the scan cannot read runs its module whole | **duplicate**: A changed unreadable source must widen its module to whole; the generated repositories include broken sources that are edited, and the property fails if any required class is skipped. | test-impact.test.ts > the selection skips no test the change can affect > over generated repositories and pushes, every test class the change reaches in a checked module runs, and every checked module's tests compile |
| a changed class a resource names, as a service file does, runs its module whole | **duplicate**: Same mechanism as the owner-whole resource test: a resource naming a changed class widens the resource's owning module; the service-file case only moves the resource to the class's own module. | test-impact.test.ts > what the reference analysis cannot see runs its module whole, and the tests that reach that module > a resource that names a changed class runs the whole module that OWNS the resource, and leaves the class's own module narrowed |
| a source in a package named gradle, a doc about gradle and a resource shaped like a build file are not triggers | **duplicate**: Asserts fullSuiteReason returns nothing for non-trigger paths, the same negative check the NOT_FULL list already runs through the same function, so a wrong trigger on any such path fails there too. | test-impact.test.ts > the full suite runs when a scope.json full path changes, and only then > a module build file, a fixture, package.json and a build-logic file the modules do not all apply are not the full suite |
| an entry one module's script reads runs that module whole, and the reason names the entry and the script | **duplicate**: Same guava bump and shape survive; the reason naming entry and script is asserted in catalog-scope. | test-impact.test.ts > an entry a module with no dependents reads runs that module alone; catalog-scope.test.ts > an entry only module scripts read selects those modules |
| an entry no build script reads runs the full suite, because the selection cannot place it | **duplicate**: An unread entry forcing the full run with that reason is asserted in catalog-scope. | catalog-scope.test.ts > an entry no build script reads cannot be placed, so every module runs and the reason says so |
| a comment in the catalog runs nothing through the catalog | **duplicate**: A comment yielding no catalog selection is asserted at the source; test-impact has no special branch for it. | catalog-scope.test.ts > a change that moves no entry, such as a comment, selects nothing through the catalog |
| selected classes filter their module's test task, which its requested check runs | **duplicate**: Its --tests filter assertion is the first three elements of the exact task list that the sibling test asserts in full, with the same selection. | test-impact.test.ts > the gradle arguments that carry the selection > a module with nothing selected drops its unit task from its check and still compiles its tests |
| a whole module adds no task: the check the scope requested already runs its tests | **duplicate**: Asserts no :app:test task, which the sibling test's exact equality on the task list already rules out for the same selection. | test-impact.test.ts > the gradle arguments that carry the selection > a module with nothing selected drops its unit task from its check and still compiles its tests |
| the selection never adds a module the scope left out: it narrows the checks the push already runs | **duplicate**: Its check that no unchecked module gets a task is the generated property's widened-tasks assertion, run over 400 generated scopes, which also covers this case. | test-impact.test.ts > the selection skips no test the change can affect > over generated repositories and pushes, every test class the change reaches in a checked module runs, and every checked module's tests compile |
| a narrowed run names what it narrowed to, and why each module runs what it runs | **duplicate**: Hook tests assert the narrowed headline, per-module class names and the exact whole-because line. | git-hooks.test.ts > a module's build file checks that module and its dependents, and does not run the full suite; a changed class filters each checked module's test task |

### tools/gate/test/test-select.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a path the graph cannot place keeps the whole directory | **duplicate**: ladder.json also matches the named input, so the other disk-read case returns the whole leg through the same line. | test-select.test.ts > a file the leg names as its own input, which no import can name, keeps the whole directory |
| a leg that is not one bun test run is returned as it is | **duplicate**: Non-bun legs hit the same early return on line 51 that the outside-tools leg already covers; the leg-shape check adds no branch that a regression would miss. | test-select.test.ts > narrowBunTest > a bun test leg outside tools/ is returned whole rather than dropped by the tools/ import graph |
| the probes that run real gradle still run when their own file changes | **duplicate**: A changed test file selecting itself is the generic rule already asserted; nothing special exists for probe files. | test-select.test.ts > a changed test file runs itself |

### tools/gate/test/typecheck.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| clean program, every file covered -> green | **duplicate**: Flagged flaky and MEASURED-REDUNDANT; its clean-program green is asserted again by the scratch-file test, which grades a clean tracked file and expects no problems. | typecheck.test.ts > typecheck wall > an untracked scratch file with errors is not the gate's business |
| a tracked file no program loads -> red by name | **duplicate**: An uncovered tracked file turns the repository-wide census red by name, so this fixture test repeats the same uncovered-file check on a smaller tree. | typecheck.test.ts > typecheck wall > this repository: every tracked .ts is covered and no file is above its baseline |

### tools/gate/test/wrapper-slot.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a build whose arguments merely contain a task named like a flag still routes | **duplicate**: Its arguments contain no flag spelling (StopDeadlineTest has no --stop), so no realistic exemption change affects only it. | the root wrapper sends a build through the gradle slot > a direct build routes, naming the slot command and keeping every argument |
