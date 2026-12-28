# Deleted tests: features-setup (40)

### features/setup/src/test/kotlin/splice/setup/auth/ClaudeCliSignInTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a poll that gets no answer is asked again, and the sign-in still lands | **duplicate**: Its null-poll-then-signed-in path is also walked by the unknown-login test, which starts with a null poll and would fail if null ended or stalled the sign-in. | ClaudeCliSignInTest > a daemon that no longer holds the sign-in ends it with its own words |

### features/setup/src/test/kotlin/splice/setup/auth/LoginCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| login takes a provider key on an install with no heads and signs it in | **duplicate**: Asserts the same 'splice key set OPENROUTER_API_KEY --stdin' line and absence of 'unknown head' that the head-name test already asserts through the same provider path. | LoginCommandTest.kt > LoginCommandTest > a head's name or command signs in its provider and says heads are deprecated |

### features/setup/src/test/kotlin/splice/setup/beside/DesktopLaunchFilesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| with no seat group the launcher is its template byte for byte, under the variables it always had | **restates-source**: Copies the launcher's variable list from source into the test and compares the file to the template it is built from; only a deliberate edit turns it red. Seat-group routing is checked by 5959. |  |

### features/setup/src/test/kotlin/splice/setup/beside/MacApplicationsLauncherTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| macOS refreshIfManaged migrates managed user bundle to system Applications and falls back when absent | **duplicate**: refreshIfManaged is a one-line wrapper over refreshManaged, and its migrate-to-system and no-op-second-refresh assertions repeat the system-Applications migration already asserted in the named test; it is MEASURED-REDUNDANT. | MacApplicationsLauncherTest > macOS prefers writable system Applications dir, migrates managed user copy, and uninstalls both |

### features/setup/src/test/kotlin/splice/setup/capability/CapabilityReadingsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Desktop on without the companion is a warning with a fix | **duplicate**: Same seatd WARN row with a fix for a missing companion; the Desktop-on variant adds no branch and the no-Desktop test already asserts the warning and install guidance. | CapabilityReadingsTest.kt > a machine without Desktop also gets a warning and sees how to install it |
| a file splice could not read is said so for both keys, with no missing key, as an item | **duplicate**: Feeds a hand-built ManagedFile.Unreadable stand-in; the real unreadable-file path is checked against the filesystem by the DesktopFactsRead test, which catches the same said-absent mistake. | DesktopFactsReadTest.kt > a file splice has no permission to read, or in a folder it cannot look into, is never said to be absent |
| a folder splice could not list is said so by folder path, never absent, as an item | **duplicate**: Uses a hand-built ManagedFile.Unlistable stand-in whose row wording is also checked against a real unlistable folder in the DesktopFactsRead test, which catches the same said-absent mistake. | DesktopFactsReadTest.kt > a folder splice can enter but not list names the folder as unlistable instead of absent |
| first-wins in a drop-in is the item to change, in that drop-in, not the main file | **duplicate**: Same WrapperSettings edit target; warning level and item for first-wins are checked in CapabilityReadingsTest. | DropInDesktopWrapperTest > first-wins in a drop-in is changed in that named drop-in, and the main file is not the one to edit |

### features/setup/src/test/kotlin/splice/setup/capability/DesktopFactsReadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a drop-in beside the file is read, with or without a main file, and named as the file holding its key | **duplicate**: Same reading and naming; absent-main case is checked by the drop-in-with-nothing-at-main test. | DropInDesktopWrapperTest > a drop-in that sets merge over a main file that sets first-wins holds the key, so only the check is to do |

### features/setup/src/test/kotlin/splice/setup/desktop/DesktopSetupTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| side-by-side profile reports SIDE_BY_SIDE mode instead of legacy STANDARD | **duplicate**: SIDE_BY_SIDE detection is asserted there and in DesktopSetupDaemonTest. | SideBySideLaunchersTest > DesktopAppMode refreshed heals legacy macOS splice-side-by-side and putIn switches cleanly to APP mode |
| putIn and takeOut preserve appliedId null with hybridPointer byte-for-byte even when entries is omitted | **duplicate**: Both take the same raw-baseline restore; null appliedId or missing entries changes nothing. | DesktopSetupTest > putIn clears hybridPointer while splice is on and takeOut restores meta byte-for-byte |

### features/setup/src/test/kotlin/splice/setup/desktop/DesktopWrapperTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| first-wins in the file is named as it is and only that key is changed there | **duplicate**: Same single-key edit and check exit 0; the main-file wording is checked in CapabilityReadingsTest. | DropInDesktopWrapperTest > first-wins in a drop-in is changed in that named drop-in, and the main file is not the one to edit |
| another program's wrapper is named beside the one wanted, check exits 1, and no effect is said | **duplicate**: Its only check, that a foreign wrapper is named and check exits 1, is asserted by the drop-in test, which also asserts the naming and exit code for the same main file. | DropInDesktopWrapperTest > another wrapper in the main file under a drop-in with merge changes only the wrapper, in the main file |
| a file nobody may read could not be read, in print and check, and is not called missing its keys | **duplicate**: An unreadable file gives the same could-not-be-read output, no creation and no absent claim that the dangling-link test already asserts for print and check. | DesktopWrapperTest > a link to nothing is not absent, it could not be read, and nothing is created at it |
| a folder splice cannot look into tells it nothing, so the file could not be read, not absent | **duplicate**: A folder without search permission yields the same could-not-be-read output, no creation and no absent claim that the dangling-link test already asserts for both verbs. | DesktopWrapperTest > a link to nothing is not absent, it could not be read, and nothing is created at it |

### features/setup/src/test/kotlin/splice/setup/desktop/DropInDesktopWrapperTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a drop-in that sets both keys over another wrapper in the main file leaves only the check to do | **duplicate**: Drop-in precedence uses one lookup for either key. | DropInDesktopWrapperTest > a drop-in that sets merge over a main file that sets first-wins holds the key, so only the check is to do |
| a drop-in folder splice cannot list makes the step a condition on what is there, not an order | **duplicate**: Its only new check is the conditional step prefix on an unlistable drop-in folder, which the named DesktopWrapperTest test already asserts for both verbs. | DesktopWrapperTest > a drop-in folder splice cannot list is named in place of its files, in every outcome of check |
| a drop-in splice cannot read as an object is named as not read, and the main file still holds its keys | **duplicate**: Same unreadable drop-in filter names it as not read. | DesktopWrapperTest > a directory named like a drop-in is named only as a place, never as one splice read |

### features/setup/src/test/kotlin/splice/setup/desktop/ManagedSettingsInstallerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| install with allowSudo false writes directly when writable and requires manual steps otherwise | **duplicate**: Its direct-writable install is the default install path, and its manual ManualRequired result with commands is what the unreadable-file test already asserts. | ManagedSettingsInstallerTest > returns manual instructions when main file is unreadable and no drop-in directory exists |

### features/setup/src/test/kotlin/splice/setup/desktop/ManagedSettingsRestoreTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| revert restores pre-existing admin processWrapper, parentSettingsBehavior, and org keys verbatim | **duplicate**: Restoring admin processWrapper, parentSettingsBehavior and org keys is asserted in full by the failed-upgrade test, which compares the whole original file after uninstall. | ManagedSettingsRestoreTest > failed launcher upgrade still restores the original admin policy when uninstalling the old launcher |
| revert restores admin processWrapper-only file instead of deleting it | **duplicate**: Keeping a processWrapper-only admin file rather than deleting it is the same branch the sudo restore test asserts, with the admin wrapper checked after revert. | ManagedSettingsRestoreTest > sudo install and revert stages restored admin processWrapper rather than deleting file |

### features/setup/src/test/kotlin/splice/setup/mcp/sync/AgyMcpAutoSyncAndPruneTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| silent loopback HTTP entry is preserved during sync | **duplicate**: Asserts only that a silent loopback entry survives a sync, which the dead-entry pruning test already checks in the same file with the same fixture shape. | AgyMcpAutoSyncAndPruneTest > dead entry pruning removes broken absolute scripts and keeps valid servers including silent HTTP |
| auto-sync respects opt-in and never touches agy config when agy is not connected | **duplicate**: Checks an unconnected agy config stays untouched with desktop off. | AgyMcpAdoptAndLifecycleTest > auto-sync syncs agy when desktop is enabled and stays opt-in when desktop is off |

### features/setup/src/test/kotlin/splice/setup/pipe/DesktopPipeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session that starts on Antigravity runs on the translator from its first line | **duplicate**: Same argv construction starts the translator. | DesktopPipeTest > a switch to Antigravity and back changes the program under the session and keeps its id |

### features/setup/src/test/kotlin/splice/setup/status/ResetZoneStatusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a machine in Chicago still reads its own daylight abbreviation | **duplicate**: Runs the same LocalTimeText rule as the Tokyo test with only a different zone; the CDT abbreviation is java.time's formatting, not our code. | ResetZoneStatusTest > a reset is said in Tokyo's hour and abbreviation on a machine in Tokyo |

### features/setup/src/test/kotlin/splice/setup/status/RuntimeNotAnsweringStatusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| providers that are not local runtimes are never probed | **duplicate**: Its cloud provider reads ready with a silent LocalHttp, which fails if non-local providers are probed. | StatusCommandTest > a head splice toml still declares is not shown |
| each distinct runtime is asked once, however many providers share it | **duplicate**: Its only new assertion counts HTTP probes to a shared runtime, an internal call count; the user-visible down map for a runtime is already asserted by the covering test. | RuntimeNotAnsweringStatusTest > a local provider whose runtime does not answer reads so, and the one that answers reads ready |

### features/setup/src/test/kotlin/splice/setup/status/StatusCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| api-key auth with no explicit env reads the derived KEY_API_KEY default | **duplicate**: It checks the derived KEY_API_KEY name for a provider, which DoctorCommandTest already asserts for the same derivation; its own assertion is a bare true/false pair. | DoctorCommandTest.kt > an api-key head with no explicit env resolves the derived KEY_API_KEY |

### features/setup/src/test/kotlin/splice/setup/wizard/DesktopOfferCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| fresh install without providers offers running splice setup with reassurance | **duplicate**: Its no-provider branch asserts only that setup ran and the gateway-mode line printed, both already asserted by the Enter-at-the-offer test's fresh-install half. | DesktopOfferCommandTest.kt > Enter at the offer turns Claude (Splice) gateway mode on, and runs setup first where no provider is |

### features/setup/src/test/kotlin/splice/setup/wizard/SeatdTouchpointsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an automatic upgrade refreshes the pin for a consented installation without output | **duplicate**: Refreshes a consented install in auto mode; quiet routine output is checked by the cleanup-notice test. | SeatdTouchpointsTest > moving splice's copy past the database change says to back it up, even in an automatic upgrade |

### features/setup/src/test/kotlin/splice/setup/wizard/SetupCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| headless setup adds no heads and restarts zero times | **duplicate**: With no ticked heads, its add list and zero restart count are trivially true; the restart-count behaviour is asserted by the daemon-restarts-at-most-once test. | SetupCommandTest.kt > Heads > daemon restarts at most once after adding heads |
| ticked api-key profiles go through the AddCommand seam | **duplicate**: It asserts that ticked api-key profiles reach ProfileAdd, which the one-failing-head test already asserts with the same add-list mechanism and names. | SetupCommandTest.kt > Heads > one failing head does not abort the others |

### features/setup/src/test/kotlin/splice/setup/wizard/SetupDetectionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an OPENROUTER_API_KEY alone is found as the key | **duplicate**: Its openRouterKey assertion is repeated by the every-credential test, which also asserts spliceOwned exactly, so this adds nothing a regression would not already fail. | SetupDetectionTest > every credential and a running daemon are all found |
| one sign-in splice holds is found by its kind | **duplicate**: Its single-kind exact-set check is the same assertion the every-credential test makes across all kinds, so a missed or extra chatgpt-oauth wire already fails there. | SetupDetectionTest > every credential and a running daemon are all found |
| a live Claude Code login is found and reported without printing its token | **duplicate**: Real detection, 'Claude Code signed in' printed, and token never shown. | SetupClaudeLoginTest > setup detects a signed-in Claude Code login, connects claude, and turns on Desktop gateway |

### features/setup/src/test/kotlin/splice/setup/wizard/SetupSeatdTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a piped install refreshes a consented seatd of another version without asking | **duplicate**: It asserts the same no-question refresh of a consented seatd; the rebuilt-same-version test already checks that path and file content, differing only in version number. | SetupSeatdTest > a rebuilt same-version seatd the person took is refreshed with no second question, once |

### features/setup/src/test/kotlin/splice/setup/wizard/SetupUpdateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| on Linux, claude-splice is pre-selected by default while desktop app is not | **duplicate**: Linux asserts the same default selection of only claude-splice as the macOS test, with the same LauncherChoice outcome, so it checks no distinct behaviour. | SetupUpdateTest > on macOS with Claude Desktop found, only claude-splice is pre-selected by default while app is opt-in |
| an unattended update with a mismatch beside an unread drop-in lists it and never says nothing is new | **duplicate**: Same unattended listing and unread-conditional wording are asserted elsewhere; unread places only change phrasing, never whether the mismatch is listed. | CapabilityReadingsTest > places splice did not read are named in one wording, and every file that needs an edit is an item |
| an unattended update with a right file beside an unread drop-in claims only what splice checked | **duplicate**: The footer wording NOTHING_NEW is a constant printed regardless of unread drop-ins, so this only repeats the nothing-new line asserted by the clean-install test. | SetupUpdateTest > an update of an install that has everything asks nothing and says there is nothing new |
| an interactive update whose offers are declined says nothing changed | **duplicate**: Its Nothing changed and not-Nothing-new assertions are repeated by the declined-desktop footer test, and its offer-label checks only restate prompt text. | SetupUpdateFooterTest > declining desktop on confirmation leaves nothing open and ends on green Up to date |
