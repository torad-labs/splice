# Deleted tests: features-diagnostics (36)

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/AccountPoolReadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a readable projection is the pools, keyed by head | **duplicate**: It only checks that a readable projection yields a Read with key codex, which the native-roster test already needs to pass before its own assertions run. | AccountPoolReadTest.kt > doctor and status read the same native roster as Accounts |
| doctor names the expired native place without suggesting a splice credential refresh | **duplicate**: Its WARN, expired-detail and no-splice-login checks are all asserted more strictly by the expired-login test, which pins the exact advice text and ADVICE fix kind. | AccountPoolReadTest.kt > an expired native login with a present credential reads expired with one advice remedy |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/AccountStatusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| status names the selected native login and counts its real roster | **duplicate**: It asserts the same native-login summary string from a hand-built view that the roster-driven test and the doctor-does-not-erase test already assert. | AccountPoolReadTest.kt > doctor and status read the same native roster as Accounts |
| the published reset has literal machine-zone and injected-clock relative wording | **duplicate**: Its Tokyo and Chicago wording checks repeat the JST formatting in the blocked-horizon test and the CDT formatting in the earliest-horizon test. | AccountStatusTest.kt > the doctor selects the earliest published horizon across accounts regardless of order |
| projection accepts labels only as JSON strings | **duplicate**: Cut the selected_label and accounts-array payload rows, which duplicate the non-string label cases already asserted in the dropping-a-selected-account test; keep only the last_switch from-123 assertion. | AccountStatusTest.kt > dropping a selected account preserves unknown selection with absent or null selected label |
| valid selection and unknown-selection metadata survive repeated renderer validation | **duplicate**: Its primary-summary and unknown-selection assertions are repeated verbatim by the head-wide fallback test and the malformed-selected-value test, and it adds no new failure mode. | AccountStatusTest.kt > AccountSelectionBoundaryTest > absent or null selection keeps head-wide primary fallback despite a rejected nonselected account |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorAuthProbeFailureTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| prerequisiteChecks never probes or reports gh even when gh is on PATH | **duplicate**: Only asserts doctor never executes gh; no user-visible output, and the prerequisite table test would catch a gh row being added. | DoctorFixIdTest > every prerequisite fix reaches the report as written, links included |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a broken topology reports the parse error with a fix | **duplicate**: Same broken-topology input and the same 'does not parse' assertion as the kept syntax-error test, flagged MEASURED-REDUNDANT. | DoctorConfigErrorAdviceTest > a syntax error names the sample a release user can reach, not a source path or deleting the file |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorConfigChecksTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a projects table with a per-head layer parses from TOML | **duplicate**: Parses a per-head project layer and checks fields already read by the kept project-layer row and disclosure tests; flagged MEASURED-REDUNDANT. | DoctorConfigChecksTest > a replace layer discloses at INFO that earlier layers are substituted |
| doctor reads unresolved slots from the served models payload without inventing null tiers | **duplicate**: Asserts a parser over a self-written JSON fixture; the unresolved-tier row it feeds is covered by the kept roster-resolution test; flagged MEASURED-REDUNDANT. | DoctorConfigChecksTest > doctor names a declared tier that the running roster cannot resolve |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorHeadChecksTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a running daemon whose heads failed draws no head row | **duplicate**: Asserts only absence of head rows with an empty lineup, which the kept gateway-serving test already exercises; flagged MEASURED-REDUNDANT. | DoctorHeadChecksTest > a gateway serving providers is set up, and a provider it left out is said with its reason |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorHeadlessProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a provider with no head and its key set is not a finding | **duplicate**: Negative no-finding assertion for the same headless provider whose missing-key case is kept; flagged MEASURED-REDUNDANT. | DoctorHeadlessProviderTest > a provider with no head and no key is a missing credential, named, as a head would be |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorLocalRuntimeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| doctor applies the daemon's per-head window override in both directions | **duplicate**: Tests window override both directions through a fake lambda; the kept real-config override test asserts the same directions through the daemon's path; flagged MEASURED-REDUNDANT. | DoctorLocalRuntimeTest > the real config override reads the head's own overrides table like the daemon does |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorOrphanWrapperTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a command the topology still names is not an orphan - the operator's claudeor | **duplicate**: Named-command-not-orphan case is covered by the kept door-commands test that asserts no orphan for the parsed head command; flagged MEASURED-REDUNDANT. | DoctorOrphanWrapperTest > configured door commands and remote links are never flagged as orphans |
| a shim link no head claims warns by name with the rm that clears it | **duplicate**: Asserts the same single WARN row, name and rm fix as the kept leftover test, which also fails if the basic warning breaks; flagged MEASURED-REDUNDANT. | DoctorOrphanWrapperTest > a leftover from a removed head still warns beside the wrapped claude link |
| the wrapped claude link is the wrapper, never an orphan | **duplicate**: Wrapped-claude-never-orphan assertion with no leftover is subsumed: the kept test requires exactly one row beside the wrapped claude link; flagged MEASURED-REDUNDANT. | DoctorOrphanWrapperTest > a leftover from a removed head still warns beside the wrapped claude link |
| the claude-splice launcher setup installs is never an orphan | **duplicate**: Installs claude-splice and asserts no orphan, a case the kept door-commands test also installs and asserts; flagged MEASURED-REDUNDANT. | DoctorOrphanWrapperTest > configured door commands and remote links are never flagged as orphans |
| a claude link that is not the shim is not judged | **duplicate**: A claude link that is not the shim is judged by the same no-orphan check as the kept same-named foreign-link test; flagged MEASURED-REDUNDANT. | DoctorOrphanWrapperTest > a same-named link to anything but our shim is never named |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorReportHardeningTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the perf tail holds the turns of a provider no head runs | **duplicate**: Asserts the perf tail lists and reads rows for a provider no head runs. | DoctorReportHardeningTest > a provider whose name a head of another provider has keeps its own rows |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorRuntimeSectionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| provider rate failures and cooldown holds are distinct ended turns | **duplicate**: It parses the same rate-limit fields and asserts the identical sentence that the full-doctor-output test already asserts for codex, so nothing new is checked. | DoctorRuntimeSectionTest.kt > non-zero provider errors and a failing perf tail are WARN rows with fixes |
| the error-counter row carries its own fix, not one borrowed from a sibling row | **duplicate**: Its row-level fix check repeats what assertRateFindingOutput already checks on the provider errors row block in the rate case, on the same code path. | DoctorRuntimeSectionTest.kt > non-zero provider errors and a failing perf tail are WARN rows with fixes |
| an unreadable mgmt key is reported unreadable, not missing | **duplicate**: A key file that cannot be read and a parent directory that cannot be entered both produce the same 'unreadable at' output, and the parent test catches the same mistake. | DoctorRuntimeSectionTest.kt > an inaccessible mgmt key parent is unreadable, not missing |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorShimAbsenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a genuinely missing wrapper still reads not linked | **duplicate**: A missing wrapper must take the not-linked branch to receive install_all. | DoctorFixIdTest > a wrapper install --all can relink carries fix_id install_all, and no operator-only row does |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorStateDirCheckTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no state_dir is silent | **duplicate**: DoctorConfigChecks.kt line 151 maps null and blank through the same takeIf/elvis path, so the blank-value silence test already covers the absent case. | DoctorStateDirCheckTest.kt > a blank state_dir is silent - treated as absent |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorSystemPromptCheckTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| append mode is silent | **duplicate**: Its explicit append-mode silence is also asserted by the second append head in the two-head test, which fails the same way if append starts warning. | DoctorSystemPromptCheckTest.kt > only the replace head warns when two heads share a provider |
| no declared mode is silent — append is the default | **duplicate**: Its head has a prompt and no mode, and the exact system-prompt row list excludes any row for it. | DoctorSystemPromptCheckTest > a strip key on a provider or a head says at INFO that the client field is edited |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorTraceRuntimeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| explicit off but running on still warns and labels next-start retention | **duplicate**: Asserts still-writes wording and pending restart; DoctorTraceCheckTest covers retention days. | DoctorPendingTraceRestartTest > the doctor route reports a trace opt-out as pending restart while config still serves the booted value |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorWireTapCheckTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| only the opted-in head has a row when two share a provider | **duplicate**: Rows are decided per head; a second head adds no new behaviour. | DoctorWireTapCheckTest > a head without the knob, or with zero, has no row - nothing is kept |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/StateLayoutDoctorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the live heads probe asks the CLI instead of adopting a root or starting the service | **restates-source**: Greps tools/e2e/src/commands/heads.ts for two literal substrings; its cut marker is absent from that file, so it scans the whole source and checks no runtime behaviour. |  |

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/accounts/OneLoginNoticeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| below the mark a login that fills fast says nothing | **removed-feature**: Asserts that the removed fast-fill rate notice stays absent; the below-mark case (79 percent, nothing said) is already asserted at line 37 of the test named in covered_by. | OneLoginNoticeTest > a command with one login says once that the login has passed 80 percent of its weekly limit |

### features/diagnostics/src/test/kotlin/splice/diagnostics/logs/FileSourcesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| log source filters a shared bounded tail without reading the whole file | **duplicate**: Checks the head filter on a 3000-line file, which the covered_by test's head-filtered tail already asserts; the bounded-read claim is never measured. | FileSourcesTest > a head's tail is its own whole lines oldest first, and tail, tailLines and tailAt agree |

### features/diagnostics/src/test/kotlin/splice/diagnostics/logs/LogSurfaceAbsenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unreadable log names itself in-band | **duplicate**: Its unreadable-directory case is the one the covered_by test drives on every third path, and that test also asserts the unreadable notice names the log path. | FileSourcesTest > every log path and state answers tailLines as the routes cut tail's text, and tail's notice whole |
| a genuinely absent log says it does not exist yet | **duplicate**: Asserts the same exact absent-log message that the covered_by test asserts for tail and tailLines, so one mistake fails both. | FileSourcesTest > a missing log says so and a non-positive tail is empty |

### features/diagnostics/src/test/kotlin/splice/diagnostics/logs/LogsCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the head filter is gone | **removed-feature**: Checks only that the removed --head flag is rejected; a silently accepted unknown option is still caught by the kept unknown-option test at line 77. |  |
| a shrink re-baselines with the bounded snapshot - roll control | **duplicate**: Its shrink-then-print assertion (gen2 a, gen2 b) is repeated verbatim in the covered_by test's first poll, which also pins the baseline. | LogsFollowDeltaTest > a discontinuity re-baselines to what was printed, not the size stat |

### features/diagnostics/src/test/kotlin/splice/diagnostics/probe/LocalRuntimeTimingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| LocalRuntimeTiming preserves defaults when env vars are unset | **restates-source**: Asserts the four private default constants equal their own literals when env is unset; the covered_by test asserts the same defaults on fallback. | LocalRuntimeTimingTest > LocalRuntimeTiming falls back to defaults for out-of-range env values |
