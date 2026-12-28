# Deleted tests: features-lifecycle (24)

### features/lifecycle/src/test/kotlin/splice/lifecycle/heads/HeadStatusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head with nothing in flight has an empty live list and its counts | **duplicate**: Its only distinct claim is an empty live list, which is the default projection already exercised by the gate test and the tier test; the released count it checks is asserted in the gate test. | HeadStatusTest.kt > the gate carries what the head measured, one live row per slot in the order held |

### features/lifecycle/src/test/kotlin/splice/lifecycle/heads/StartHeadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a lookup refusal keeps its response and never audits a start | **duplicate**: It runs the same resolver-null refusal path with a start instead of a stop, asserting the same 404 body and empty audit list, so a mistake in that path is already caught by the stop variant. | HeadOperationsTest.kt > a lookup refusal prevents a stop effect and its audit |

### features/lifecycle/src/test/kotlin/splice/lifecycle/restart/ForeignUnitRestartRefusalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a different HOME on a different port, is refused with both homes named | **duplicate**: Same UnitOwner check; the surviving start test asserts the refusal names both homes. | ForeignUnitStartRefusalTest > a scratch home starting the everyday unit is refused and starts nothing |

### features/lifecycle/src/test/kotlin/splice/lifecycle/restart/RestartThroughUnitTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a wrapper shutdown carries the first observed PID to the receiver | **duplicate**: It only asserts zero shutdowns reached a replacement, the same assertion as the named test; the message text it also checks is diagnostic. | RestartThroughUnitTest > a replacement during the wait must not receive the original daemon's shutdown |
| the unit's own daemon is restarted through the unit, never stopped here and the unit started | **duplicate**: Same active-unit scenario with no state given, asserting the same restart and zero shutdowns as the named test, which already exercises that path. | RestartThroughUnitTest > a unit whose state cannot be read is asked whether it is active |
| a daemon the unit is not running is stopped here and the unit started, as before | **duplicate**: Stops a daemon and starts the unit for an inactive unit, the same path the named test covers with explicit inactive and failed states; only the fallback exit-code read differs. | RestartThroughUnitTest > a unit at rest holds no daemon, so one on the port is stopped here and the unit started |

### features/lifecycle/src/test/kotlin/splice/lifecycle/seatd/SeatdInstallerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a checksum mismatch never lands | **duplicate**: A mismatched archive is asserted to report checksum and leave the installed seatd untouched. | SetupSeatdTest > a failed refresh says so, goes on and leaves the launchable seatd as it was |

### features/lifecycle/src/test/kotlin/splice/lifecycle/start/ForeignUnitStartRefusalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a unit serving another control port is refused | **duplicate**: Port comparison is one shared check, asserted by the restart test; start wiring is asserted by the scratch-home start test. | ForeignUnitRestartRefusalTest > a unit whose daemon serves another control port is refused and named |
| a different HOME alone is enough to refuse | **duplicate**: Home-only refusal of the shared check is asserted by the restart sibling. | ForeignUnitRestartRefusalTest > a different HOME alone is enough to refuse |

### features/lifecycle/src/test/kotlin/splice/lifecycle/start/SupervisedStartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no selector and a unit on the box routes to the unit, by the configured name | **duplicate**: It only checks the default-named unit is routed to, which the covered CLI start test reaches through the same default config and asserts the 'start UNIT' call. | SupervisedStartTest.kt > with the unit on the box the CLI starts it, waits, and never spawns beside it |
| no unit on the box routes to the raw spawn | **duplicate**: It checks only that a missing unit routes to raw spawn; the covered test uses the same no-unit environment and also asserts the spawn count. | SupervisedStartTest.kt > a selector override or no unit takes the raw spawn, and systemctl start is never run |

### features/lifecycle/src/test/kotlin/splice/lifecycle/units/ListenerSocketsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| under steady requests, a removed head loses its socket and a moved head is held on its new port | **duplicate**: Retiring a removed listener's socket is asserted by the server test; replacing changed unit bytes by SpliceUnitsTest. | ListenerSocketsTest > a server listener gets a non-loopback IPv4 or IPv6 socket unit and is retired when removed |

### features/lifecycle/src/test/kotlin/splice/lifecycle/units/SpliceUnitsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| install lays the daemon's unit where systemd looks for a user's installed units, marked as splice's | **duplicate**: The covered test already asserts the daemon unit is laid with splice's marker, and the overrides-folder check is in another covered test. | SpliceUnitsTest.kt > the MCP front's units are laid beside the daemon's, each marked as splice's |
| the user manager reloads after splice lays a unit, so systemctl sees it at once | **duplicate**: The covered test requires the only action heard to be daemon-reload, so it fails if no reload is sent, which is the only thing this test checks. | SpliceUnitsTest.kt > laying never starts, stops, restarts or enables a unit |

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeAftercareTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an auto aftercare runs its steps and prints no list | **duplicate**: An auto aftercare with an open seatd gap is asserted to print no list. | SeatdTouchpointsTest > only a consented existing installation is refreshed by the new release and auto is quiet |

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeAttestationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| stage and latest never invoke gh even when gh is signed in or would time out | **duplicate**: The covered protected test already asserts that remote upgrade never calls gh, and this test repeats that rule on the stage and latest paths. | UpgradeCommandTest.kt > a remote upgrade verifies sha256sums alone and never calls gh whether absent signed out or signed in |

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a candidate whose config check cannot answer is not activated and nothing is restarted | **duplicate**: The covered test already asserts an exit-2 config check without a verdict refuses the switch and leaves the live version; the upgrade variant repeats it. | UpgradeChoicesTest.kt > only unchecked permits a switch without a verdict, never a version that does not serve |
| turns still in flight at the wait's limit leave the candidate staged and nothing restarted | **duplicate**: Same wait-limit refusal with two turns in flight, asserting nothing is activated. | UpgradeSlotsTest > an upgrade the wait declines leaves previous naming the build it named |

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeDaemonRestartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an upgrade that changes the launcher waits for every compaction before the unit restarts | **duplicate**: Changed launcher forcing a whole restart is asserted here; compaction waiting before whole restarts by the hand-over tests. | UpgradeDaemonRestartTest > a supervised unit hands over via SIGHUP when launcher matches and falls back to restart when it differs |

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeDownloadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a stage over http refuses an asset whose sum is wrong and stages nothing of it | **duplicate**: Its only extra is a sha mismatch message and empty staging after a bad checksum, which the preflight test already asserts for a different asset. | UpgradePreflightTest > a verification failure after the jar was fetched leaves no staging either |

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeRollbackBuildTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the unchanged daemon cannot confirm a rollback even if it reports the saved fingerprint | **duplicate**: It only re-checks the unchanged-PID refusal, which the same-version upgrade test asserts through the same verification path. | UpgradeRollbackBuildTest > upgrading out of a same-version rollback slot requires a new PID serving the candidate build |

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeSlotsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an explicit rollback that does not serve undoes the flip and does not refuse the running release | **duplicate**: A failed rollback undoing the pointer flip and not refusing the running release is asserted by the wrong-build rollback test, using the same undo code. | UpgradeRollbackBuildTest > a ready daemon running the wrong build of the same version never confirms rollback |
| a replaced folder a pointer names comes back when the replacement is not activated | **duplicate**: Its unit-level settleAside restore duplicates the end-to-end failed-upgrade test that restores previous and its bytes through the same helper. | UpgradeSlotsTest > a failed upgrade reusing the previous slot name restores previous and its original bytes |
| a replaced folder keeps its replacement once that is activated | **duplicate**: Keeping the replacement after activation is asserted end to end by the activating-upgrade test, which checks the new bytes and no leftover copy. | UpgradeSlotsTest > an upgrade that activates replaces the folder previous named and keeps no copy of it |
