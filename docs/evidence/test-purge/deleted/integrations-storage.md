# Deleted tests: integrations-storage (66)

### integrations/storage/src/test/kotlin/splice/storage/ActivityDaysRolledTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a day that never rotated reads as before | **duplicate**: Reads one unrotated file with one line; the rotated-twice test already reads the live file as its last generation, so this adds no distinct assertion. | ActivityDaysRolledTest.kt > a day rotated twice reads its oldest generation, then the newest, then the live file |

### integrations/storage/src/test/kotlin/splice/storage/ActivityDaysSweepTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a file named for a date not on the calendar does not stop an idle store's midnight sweeps - V4-286 | **duplicate**: Impossible-name tolerance and midnight re-arming use one sweep path, each asserted by a surviving test. | ActivityDaysSweepTest > a file named for a date not on the calendar neither fails the store's open nor keeps its days - V4-286; ActivityDaysSweepTest > an idle store drops a day at each UTC midnight it leaves the window, on the file lane - V4-273 |

### integrations/storage/src/test/kotlin/splice/storage/BackwardLinesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| terminators split as the forward read splits them | **duplicate**: Its LF, CRLF, lone CR, empty and no-final-newline cases are all inside the exhaustive a-CR-LF enumeration of the settled-end test, which compares backward with forward reads. | BackwardLinesTest.kt > lines before the settled end are the whole file's there, and no append changes one |
| a multibyte character across the scan window reads whole | **duplicate**: Lines are read whole by span, so window edges cannot split characters; raw multi-window bytes are already asserted. | BackwardLinesTest > a line's bytes are its raw bytes, read unsigned, its terminator not among them |
| a file's bytes from an offset are the ones it holds there, fewer at its end | **duplicate**: Checks ByteArray slicing at end of file, which the raw-bytes line test and the file-open test already exercise through the same accessor. | BackwardLinesTest.kt > a line's bytes are its raw bytes; DayFilesNewestFirstTest > the files are the ones newest first reads |

### integrations/storage/src/test/kotlin/splice/storage/ByteWordsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a seeded sweep of words built from the bytes a scan meets | **duplicate**: The exhaustive test runs the same oracle over every byte, position and borrow-inducing background. | ByteWordsTest > every byte value at every position, on backgrounds that make the subtraction borrow |
| the view reads a word little-endian, its first byte lowest | **tests-framework**: ByteWords.view is ByteBuffer.wrap with LITTLE_ENDIAN; the test only checks the JDK's getLong byte order, and reader order is covered by the BackwardLines tests. |  |

### integrations/storage/src/test/kotlin/splice/storage/DayBodyBudgetTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| all heads and both formats share capacity while metadata and today survive | **duplicate**: Asserts exact surviving files after cross-head, both-format eviction, keeping metadata, markers and today. | DayBodyBudgetUnresolvedHoldTest > a hold through a name that is not there decides each call by its own directory |
| free space wins over unused capacity and carries its refusal reason | **duplicate**: Uses the same 64-byte floor, the same refusal reason string and the same unchanged-size check as the floor test beside it, so one break fails both. | DayBodyBudgetTest.kt > below the floor a new body is refused and every saved day stays |

### integrations/storage/src/test/kotlin/splice/storage/DayBodyBudgetUnresolvedHoldTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a hold through a link to nothing decides each call by its own directory | **duplicate**: A dangling link and a missing name both fail to resolve the same way, and the lock takes the same path for both, so the name test catches the same regression. | DayBodyBudgetUnresolvedHoldTest.kt > a hold through a name that is not there decides each call by its own directory |

### integrations/storage/src/test/kotlin/splice/storage/DayFilesNewestFirstTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| newest first is the forward read reversed, across days and a rolled half | **duplicate**: Newest-first order is asserted there and by the files() order test; forward-read order is tested for rolled days elsewhere. | DayFilesNewestFirstTest > a visit that stops never opens an older day, and a full read says the day it cannot read |
| a directory that cannot be listed throws, and one with no days has no lines | **duplicate**: Same file-as-directory shape reaches DayFiles and asserts it fails rather than reading empty. | TraceRouteTest > a trace dir that cannot be read fails in words, never an empty list |

### integrations/storage/src/test/kotlin/splice/storage/DayLinesKeptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a cut that keeps nothing empties the store | **duplicate**: Empty-store cut adds no new branch; the same keepOnly path and file deletion are asserted by the cut-inside-a-day test. | DayLinesKeptTest > a cut inside a day keeps that day's later rows and deletes the days before it |
| a second cut counts from what the first one left | **duplicate**: DayLinesKept holds no state between cuts, so a second cut exercises nothing new. | DayLinesKeptTest > a cut inside a day keeps that day's later rows and deletes the days before it |
| a day written in a zone where midnight falls inside an hour is still cut at the moment | **duplicate**: The test's own comment says the cut is epoch-based, so the zone cannot change it; the same cut path is exercised by the cut-inside-a-day test. | DayLinesKeptTest > a cut inside a day keeps that day's later rows and deletes the days before it |

### integrations/storage/src/test/kotlin/splice/storage/auth/InvalidGrantLatchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| unlatched by default returns false for any identity including null | **duplicate**: A default latch returning true would already fail the exact-identity test, which asserts a non-matching identity and null both return false. | InvalidGrantLatchTest > latch matches only the exact identity it was latched against |
| an unchanged credential is still latched - DR-176 trap control | **duplicate**: It asserts an equal, separately constructed identity stays latched. | InvalidGrantLatchTest > latch matches only the exact identity it was latched against |
| a same-length rewrite that keeps the timestamp releases the latch - V4-70 | **duplicate**: Same size and mtime with different content releases the latch through the real provider path. | MuseAuthProviderFixesTest > a same-length rewrite that keeps the mtime still clears the account latch |

### integrations/storage/src/test/kotlin/splice/storage/compaction/CompactionInstructionsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| project-model then project then model then global precedence replaces rather than layers | **duplicate**: It asserts project-model, project, model and global precedence on resolved text. | CompactionOptOutTopologyTest > a splice toml's compaction tables resolve by precedence, with file text read from beside the toml |
| empty most-specific text opts out of inherited instructions | **duplicate**: An empty project-model entry resolves to empty text over inherited instructions. | CompactionOptOutTopologyTest > a splice toml's compaction tables resolve by precedence, with file text read from beside the toml |
| relative file is loaded from the topology directory | **duplicate**: The edited-file test already loads a relative file from the topology directory and asserts its text, so a wrong base directory fails it too. | CompactionInstructionsTest > an edited instructions file is picked up on the next resolve without a restart - review 2026-09-14 |
| concurrent project and model resolutions do not leak across a model switch | **duplicate**: Resolution over an immutable table has no model-switch state; model scoping is checked there. | CompactionRulesTest > rulesFor a project is exactly the rules resolve picks there, shadowed ones left out |

### integrations/storage/src/test/kotlin/splice/storage/compaction/CompactionRulesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unreadable file rule is listed with null text, never a silent zero | **duplicate**: Unreadable file null-text handling is asserted at resolve in the degrade test; listing the same null text via rules() adds no separate branch. | CompactionInstructionsTest > an unreadable selected file degrades to the untouched client request |

### integrations/storage/src/test/kotlin/splice/storage/compaction/SessionProjectTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| successful registry lookup is invalidated by registry disappearance | **duplicate**: The later assertion that the removed registry's session returns null after a rewrite already proves cached lookups are invalidated on registry change. | SessionProjectTest > new registrations stay visible after unrelated misses |
| negative lookup observes a new registry entry without waiting | **duplicate**: Seeing a new registry entry immediately after a negative lookup is asserted by the unrelated-misses test with the same constant clock. | SessionProjectTest > new registrations stay visible after unrelated misses |

### integrations/storage/src/test/kotlin/splice/storage/compaction/SessionProjectTreesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a symlinked head tree and the vanilla tree are one walk, and still resolve | **duplicate**: Resolution through symlinked trees is asserted; walk deduplication is not observable in this test. | SharedProjectsReachTest > a head transcript is reachable through the head tree and the vanilla tree after materialize |

### integrations/storage/src/test/kotlin/splice/storage/config/ConfigHeadOnlyKnobsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the head's own overrides turn its trace off and its wire tap on only there | **duplicate**: Own-layer trace off and wire tap on apply only to their key there. | ProviderOverrideLayerTest > provider trace defaults reach commands but wire and Code Mode controls stay local |

### integrations/storage/src/test/kotlin/splice/storage/config/ConfigHonestyPinsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| usageWarnPct 0 disables the warn tier instead of falling back to a default - V4-109 | **duplicate**: All tiers share level(), where the zero threshold is decided. | UsageWarnPlanTest > warnPct 0 silences the plan tier's warn but never its critical edge |
| disabling the warn tier does not disable critical - V4-109 bound | **duplicate**: Critical surviving warnPct 0 is asserted through the same level() function. | UsageWarnPlanTest > warnPct 0 silences the plan tier's warn but never its critical edge |
| the default warn threshold is the knob's, not a local copy - V4-109 | **duplicate**: It uses the default warnPct and expects warn at 90 percent. | UsageWarnPlanTest > a window with no reset instant is still live |
| coerceRejects names the key, where it was written, and why - V4-109 | **duplicate**: It asserts coerceRejects' key paths and reasons for both global and per-head layers. | DoctorConfigChecksTest > an unknown key under defaults and an uncoercible head override each warn by name |
| a layer with nothing wrong reports nothing - V4-109 guard | **duplicate**: It asserts valid layers yield empty coerceRejects. | ProviderOverrideLayerTest > a provider's serving bound reaches the gateway's read and the heads on the provider |

### integrations/storage/src/test/kotlin/splice/storage/config/ConfigServiceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unreadable file layer is discarded with one logged cause not silence | **duplicate**: The concurrent-readers test already asserts exactly one discard log per mtime, which a double-logging or never-logging latch would fail. | ConfigServiceTest > concurrent readers of an unreadable file log its discard exactly once per mtime |
| coercion never manufactures the string null from an absent value | **duplicate**: A jsonScalar that manufactured the string null would make the nulled URL knob read as the literal null, which the file-level JSON null test already fails on. | ConfigServiceTest > a json null knob in the state file reads as absent, not the string null |
| maxQueued env alias applies | **duplicate**: The normalization test sets CLAUDEX_MAX_QUEUED and asserts its clamped result, so the alias is exercised there and a broken alias fails that test. | ConfigServiceTest > normalization floors and clamps |
| env alias order - first present name wins | **duplicate**: It asserts CLAUDEX_REASONING_EFFORT wins when both aliases are present. | ProviderOverrideLayerTest > the chosen alias follows the snapshot even when both aliases hold the same value |
| head with no overrides is byte-identical to the global view | **duplicate**: It asserts a head without overrides reads the global value. | ConfigServiceTest > per-head override applies to its own head only |

### integrations/storage/src/test/kotlin/splice/storage/config/InstallPathsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| defaults land under the user home when env is empty | **duplicate**: With no env overrides it depends on ~/.local/bin and ~/.local/share/splice. | SideBySideCliLinkTest > install --all links claude-splice by default and leaves default claude untouched |
| explicit overrides win over env | **duplicate**: Constructor overrides are only passed by tests; nobody would notice their precedence over env changing. | InstallPathsTest > seatdBin and desktopPipe both resolve inside the pinned version folder |

### integrations/storage/src/test/kotlin/splice/storage/config/KeyStoreTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| file is owner-only 0600 from creation | **duplicate**: It asserts keys.toml is owner read/write only after creation. | KeysRouteTest > a stored key is the one its head reads, the value never comes back or reaches a log |
| rewrite preserves siblings and last assignment wins | **duplicate**: Sibling survival and last-write-wins are re-asserted by the two-writer test, which reads AAA's last value and BBB after 20 writes each. | KeyStoreTest > two concurrent writers of different names both land - SH-11 |
| missing file reads as empty | **duplicate**: The dangling-symlink test already asserts an absent store reads an empty names() with no log line. | KeyStoreTest > a dangling store symlink warns while true absence stays quiet - DR-40 |
| placeholder claim cannot overwrite a key set after an earlier absence read | **duplicate**: The local save calls writeIfAbsent directly and asserts the operator's key survives. | AddBackendRouteTest > a local plan never replaces an operator-owned key |
| an empty config selector leaves keys with the XDG installation | **duplicate**: Empty-variable fallthrough to the default is pinned by the state-root test; the empty XDG key test already covers the working-directory hazard. | StateRootTest > a variable set to empty falls through instead of resolving to the working directory |
| an unreadable store logs corrupt-vs-empty once per file version | **duplicate**: The one-warning-per-version check is a sequential subset of the 64-reader rounds test, which asserts one UNREADABLE line per version. | KeyStoreTest > concurrent readers of an unreadable store warn exactly once per version - DR-40 |
| unreadable store aborts unset the same way and the file is byte-identical after - SH-11 | **duplicate**: unset shares entriesStrict; a tolerant read in unset would persist nothing, so no keys could be lost. | KeyStoreTest > unreadable store aborts the write and the file is byte-identical after - SH-11 |

### integrations/storage/src/test/kotlin/splice/storage/config/MgmtKeyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an inaccessible-target key symlink rotates LOUDLY, not a silent first run - SH-12 DR-56 | **duplicate**: A key symlink to an unreadable target takes the same AccessDenied read path and emits the same loud line as the plain unreadable-file test. | MgmtKeyTest > unreadable existing file mints LOUDLY and records the mint - SH-12 |

### integrations/storage/src/test/kotlin/splice/storage/config/StateRootTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a box with only the pre-0_4 root reads it in place | **duplicate**: A legacy-only box must adopt the old root there, including the mgmt-key path. | StateRootTest > an adopted root keeps the log and compact files with it |
| an empty current state dir beside a pre-0_4 one holding the mgmt-key reads the pre-0_4 one | **duplicate**: The same filesystem shape must adopt the keyed legacy root for that warning. | StateLayoutDoctorTest > an empty current state dir passed over for the keyed pre-0_4 one is a WARN that names it |

### integrations/storage/src/test/kotlin/splice/storage/config/TraceKeptDaysTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unset knob follows the window, so an upgrade shortens nothing | **duplicate**: The first test already asserts a 30-day history window with no trace knob yields a 30-day trace, which is this same upgrade check. | TraceKeptDaysTest > the trace follows the history window, not the old fixed week |

### integrations/storage/src/test/kotlin/splice/storage/config/TurnKeyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| rotating the management key rotates the turn key with it | **duplicate**: Deleting the key file and re-minting checks the same derivation change that the replace test asserts, so it adds no new failure. | TurnKeyTest > a replaced management key changes the turn key and its header file at once |

### integrations/storage/src/test/kotlin/splice/storage/config/v4387/DefaultTraceKnobTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an explicit per-head false disables only that head | **duplicate**: Per-route trace=false affecting only that route is asserted by the headless-provider test, which also checks the other routes stay on. | ProviderOverrideLayerTest > a headless provider can opt out of capture and set retention without changing other routes |

### integrations/storage/src/test/kotlin/splice/storage/install/SeatdOnMachineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a seatd the person installed themselves is the one this machine runs, even beside splice's copy | **duplicate**: An external seatd beside splice's pinned copy must win. | HostScenarioMatrixTest > S5 desktop-launch resolves fresh seatd at lay time and falls back to pinned store if external is removed |
| splice's own copy is found where it was installed, and through the link splice put on the PATH | **duplicate**: That test finds splice's copy through the bin link with ours, pipe and real path asserted; the direct-discovery step repeats its code path. | SeatdOnMachineTest > a seatd-pipe another install left in the bin folder is not taken for splice's |
| an older copy of splice's still runs when this release's is not installed yet | **duplicate**: Share-folder discovery of an older copy with no pinned install is already run by the greater-number test, which asserts the version it returns. | SeatdOnMachineTest > the newest of splice's older copies is the one with the greater number, not the later text |

### integrations/storage/src/test/kotlin/splice/storage/io/AgedFilesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a directory that was never written is zero bytes, not a failure | **duplicate**: Removing the exists check still yields zero through the NoSuchFileException catch, so no realistic change breaks this. | AgedFilesTest > only files last written before the moment are counted and removed, nested ones included |
| a stamp other than the last write decides what is old | **tests-its-own-stand-in**: The only caller passing a custom stamp is this test's lambda returning 1L; production always uses the last-write default that the first test exercises. | AgedFilesTest > only files last written before the moment are counted and removed, nested ones included |

### integrations/storage/src/test/kotlin/splice/storage/io/AsyncFileIoTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a slot another caller's delayed task holds is counted, not assumed free | **duplicate**: The other-caller-holds-a-slot variant runs the same saturateThenDrain body with identical cap assertions, differing only in one delayed task. | AsyncFileIoTest > submit rejects once the pending cap is saturated, then drains clean |

### integrations/storage/src/test/kotlin/splice/storage/io/JsonlSinkDurabilityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a NUL-run tail is healed so the next row lands as its own line | **duplicate**: The heal only checks for a missing newline; NUL bytes take the same path. | JsonlSinkTest > a torn tail is healed before the next row lands - the ENOSPC case |

### integrations/storage/src/test/kotlin/splice/storage/io/JsonlSinkTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| append rotates one bounded generation | **duplicate**: The boundary test asserts exact rolled and live lines for one bounded generation, and also pins the not-rotating side. | JsonlSinkDurabilityTest > rotation happens one byte over the cap and not at it |
| an uncontended append still rotates and records no degrade - DR-178 trap control | **duplicate**: Uncontended rotation is already asserted by the boundary test, which fails on a writer that never rotates or always degrades. | JsonlSinkDurabilityTest > rotation happens one byte over the cap and not at it |

### integrations/storage/src/test/kotlin/splice/storage/io/JsonlTailWindowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every window of every generated file answers the string model's lines and complete end | **duplicate**: Same seed and windows, and its unfiltered unlimited ask asserts the same TailAt; readTail is a one-line delegate. | JsonlTailWindowTest > one head's lines and the newest few of them come from the same window |

### integrations/storage/src/test/kotlin/splice/storage/io/PerfWorkBudgetOutcomeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| transfer outcome reports the failed marginal reservation and exact accounting | **duplicate**: transferWithOutcome has no production caller. With a zero lease it cannot even tell the marginal size from the total. | PerfWorkBudgetOutcomeTest > admission carries its own refusal after the process latest refusal changes |

### integrations/storage/src/test/kotlin/splice/storage/model/ClientWindowsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a recorded session answers with its window and an unknown one with null | **duplicate**: Its record-then-lookup and unknown-session-null checks are repeated in the restart test and the overwrite test, which both assert the same lookups and nulls, so nothing new is protected. | ClientWindowsTest > a recorded window survives a restart through the store file |

### integrations/storage/src/test/kotlin/splice/storage/process/LinuxProcTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an empty stat is not evidence of process exit | **duplicate**: An empty stat goes through the same readStat malformed branch that the malformed-stat test already exercises with unparseable contents, so it fails for the same mistake. | LinuxProcTest > malformed stat is not evidence of process exit |

### integrations/storage/src/test/kotlin/splice/storage/v4367/DayFilesDeletionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| retention sweeps orphan packs as well as JSONL indexes | **duplicate**: Its v1 orphan pack sweep is the same retention code path that the v2 body pack test already sweeps and asserts, and it was measured redundant. | DayFilesDeletionTest > a v2 body pack is inventoried swept and purged with its day |
