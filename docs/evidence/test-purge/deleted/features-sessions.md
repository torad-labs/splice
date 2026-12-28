# Deleted tests: features-sessions (30)

### features/sessions/src/test/kotlin/splice/sessions/command/peer/PeerLinesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| status prints delivered socket receipt with timestamp | **duplicate**: PeerLines.status renders every receipt through one line template, so the delivered text uses the same branch that the refused-receipt text assertion already exercises. | PeerStatusJsonTest > without --json the status prints its text lines, not the record |

### features/sessions/src/test/kotlin/splice/sessions/command/peer/PeerMcpStdioTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| already-registered seatd-pipe session peer is reused without re-registering | **duplicate**: Its no-re-register and bearer-key checks repeat the self-heal test's registeredBodies size and bearer assertions, which fail for the same re-register mistake. | PeerMcpStdioTest > unregistered seatd-pipe self-heals with nativeInbox once daemon answers and keeps existing hooks |

### features/sessions/src/test/kotlin/splice/sessions/command/peer/PeerStatusJsonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| --json prints a send with no receipt yet with its receipt null, never as delivered | **duplicate**: The command prints the stored record unchanged, so a null receipt reaching stdout as null is the same passthrough the refused-record test already asserts. | PeerStatusJsonTest > --json prints the stored send and its refused receipt as they are, after one read |

### features/sessions/src/test/kotlin/splice/sessions/http/HeadlessSessionRowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a served headless session appears once with its harness id and launch labels | **duplicate**: Asserts the same row fields and labels, and exactly one row. | HeadlessDoorLaunchDaemonTest > a headless launch with no installed mods appears in both session listings after a turn |
| a registry session keeps its own row and labels instead of a headless twin | **duplicate**: It sets up a live registry file and a live headless launch for the same id and asserts one row with the registry cwd and labels; the later test asserts the same outcome with the same setup plus an ended launch row. | HeadlessSessionRowTest.kt > a live registry session keeps its row when a headless run serves the same id |

### features/sessions/src/test/kotlin/splice/sessions/http/SessionContinueTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| nothing is started on top of a client that would not exit | **duplicate**: A timed-out exit with nothing started is already asserted there (terminal.opened empty, only /exit sent); the MEASURED-REDUNDANT row adds no distinct behaviour. | SessionContinueTest.kt > a client its first exit left at a question gets no second one typed into it |

### features/sessions/src/test/kotlin/splice/sessions/http/SessionDriveTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an option with a description under it is answered by its number | **duplicate**: Parsing of that screen is checked there; pressing a numbered choice by SessionDriveTest's answer test. | ScreenChoicesTest > a question whose options carry descriptions is read whole, as either form of the client draws it |

### features/sessions/src/test/kotlin/splice/sessions/http/SessionEndingRowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session at its plan's limit names the outcome, the account and when the window comes back | **duplicate**: Same three ended_by fields asserted end to end. | SessionLimitSurvivesRestartTest > the app test asserting ended_by outcome, account and reset_ms after a plan limit |

### features/sessions/src/test/kotlin/splice/sessions/http/SessionTurnsRowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session nothing counted carries no turns key at all, rather than a zero | **duplicate**: The uncounted-session case asserts only absence of turns, which the OUTSIDER check in the named test already asserts; the flagged row adds only a turns_partial check on the same absent count. | SessionTurnsRowTest.kt > each row carries its own count and never another session's |

### features/sessions/src/test/kotlin/splice/sessions/http/SessionsActivityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a long line ends on its last whole word and an ellipsis, never mid-word | **duplicate**: Its cap also falls mid-word, so the same whole-word branch and exact output are checked. | SessionsActivityTest > a line cut short drops the stop or comma before its ellipsis |
| what a person or the model said is passed through as text | **duplicate**: Its only assertion, that JSON-looking assistant text passes through unchanged, is the same pass-through path the markdown row already exercises on assistant messages. | SessionsActivityTest.kt > markdown is read, not shown, so headings, bullets, quotes, bold, italic, code and links keep only their words |

### features/sessions/src/test/kotlin/splice/sessions/http/SessionsConsoleRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the transcript route reads the session's own head tree and reports the path and the counts | **duplicate**: Same payload shape, root priority, 404 and 400, with the real reader. | SessionsTranscriptCompositionTest > the real reader serves a headed session from its own tree and counts what it skipped |

### features/sessions/src/test/kotlin/splice/sessions/http/TeamStartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a member whose session is live is not started a second time | **duplicate**: Same live-member refusal as the stale-row test, which also fails if a running member is started again; the stale test catches the regression this one would. | TeamStartTest > a member quiet for over half an hour is still running, and is not started a second time |
| an answer presses the choice the person picked, in that member's own pane | **duplicate**: Member-pane routing is shared onSession; digit presses are checked by SessionDriveTest. | TeamStartTest > stop presses the stop key in the terminal splice opened, and refuses a session it did not open |

### features/sessions/src/test/kotlin/splice/sessions/http/TeamsEconomicsChecksTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a refusal-only team needs no rate card to price zero | **duplicate**: The zero-without-card rule is TurnPrice's; team-level zero refusal is checked by the sibling local-refusal test. | TurnBillObservedPriceTest > an empty no-request bill needs no rate card or model id |

### features/sessions/src/test/kotlin/splice/sessions/http/TeamsRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a local day read after UTC midnight keeps the labels its morning wrote | **duplicate**: Activity labels written on both sides of UTC midnight and read back over a local-day window are already asserted by the from-to read test with the same retention. | TeamsRoutesTest > a from-to read is the caller's own day, both sides of UTC midnight, and a query naming no day is a 400 |

### features/sessions/src/test/kotlin/splice/sessions/note/PeerNoteSocketTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a note is written as its frame to a socket that passes every check, and the answer is submitted | **duplicate**: Same inbox, frame and Submitted assertions as the version loop, which also checks the frame; it adds no distinct behaviour. | PeerNoteSocketTest > a session on any version the probe proved is sent the note |

### features/sessions/src/test/kotlin/splice/sessions/note/SessionNoteRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a note to a session on 2-1-286 is handed to the sender with that version intact | **duplicate**: The route never reads the version; it passes the registry record unchanged, and version gating is tested on the socket writer. | SessionNoteRouteTest > the target is the registry's, so any other field in the request is ignored |

### features/sessions/src/test/kotlin/splice/sessions/peer/codex/CodexPeerStoreTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the daemon's next start still knows the codex peer and its thread | **duplicate**: A fresh store must load the codex peer there; owner persistence across reload is checked in CodexNamedPeerTest. | CodexPeerRunTest > a journaled message reaches the thread as a turn, the record shows it busy and bound, and a close ends it |

### features/sessions/src/test/kotlin/splice/sessions/peer/store/PeerOwnerProcessesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a Claude Code harness run from its versioned install is the registration's owner | **duplicate**: Same versioned-install path as the (deleted) variant with only the suffix removed, so the plain case is already asserted. | PeerOwnerProcessesTest > a Claude Code harness whose version was replaced by an update is still the owner |
| agy and configured extra harness binaries are recognized as owners | **duplicate**: That needs agy recognized; extra program names are exercised by the seatd-pipe tests. | PeerAttachAndDefaultAsTest > repeated attach beneath Desktop JVM preserves its native agy peer and key |

### features/sessions/src/test/kotlin/splice/sessions/prompt/ScreenChoicesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the input box's own mark at the margin is never read as a menu | **duplicate**: Its only claim, that the input box's margin mark is not a menu and is read as the draft, is asserted again by the covered test on the same box. | ScreenChoicesTest > a menu quoted in the last reply above the input box is not a menu, and the box is still read |
| the choices are the ones the client drew, in order, each with the key that answers it | **duplicate**: Its label and key-per-choice assertions on the permission screen are repeated for the question screen, which checks the same labels and CHOICE_1 to CHOICE_4 keys. | ScreenChoicesTest > a question whose options carry descriptions is read whole, as either form of the client draws it |
| the option the client is pointing at is the one marked here | **duplicate**: Checking which option is marked here is already asserted by the covered test's here list, so this one only repeats it on the permission screen. | ScreenChoicesTest > a menu drawn without numbers is still read, in order, pointer and all, and marked as answered by pointing |
| the question above the choices comes back as the client wrote it | **duplicate**: It asserts asked equals the question text, which the covered test already checks on the question screen before it checks the choices. | ScreenChoicesTest > a question whose options carry descriptions is read whole, as either form of the client draws it |

### features/sessions/src/test/kotlin/splice/sessions/registry/ForegroundToolsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a foreground tool remains live beyond the stale window without provider traffic | **duplicate**: A START with no end stays LIVE after 45 minutes, which the covered test asserts in the same way before its eviction check. | ForegroundToolsTest > completed calls cannot evict the only still-running foreground call |
| an async end arriving first cannot be reopened by its late start | **duplicate**: An end recorded before its start cannot reopen the call, which the covered test asserts for the answered-then-ended tool path. | ForegroundToolsTest > a request that answers a call before its own turn's end is recorded cannot be reopened by that end |

### features/sessions/src/test/kotlin/splice/sessions/registry/ProcessEnvironmentTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a splice marker without a launch record is not placed on a head | **duplicate**: A SPLICE=1 marker with no launch record stays Unknown, which the covered test asserts for the same marker on a non-door URL. | ProcessEnvironmentTest > a session with no launch record whose base URL is this machine's door is on the door |

### features/sessions/src/test/kotlin/splice/sessions/registry/RecordedSessionsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a door session that ended is listed on its door, and survives a restart | **duplicate**: The ended door session's route is asserted as the door and its GONE state, which the covered test checks for the door place; it does not restart anything. | RecordedSessionsTest > a session resumed on the door, or back on a head, is listed where it last ran once it ends |

### features/sessions/src/test/kotlin/splice/sessions/registry/SessionRegistryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| live, stale and gone are derived from the pid and updatedAt, never from status | **duplicate**: Its busy-means-live, idle-means-stale and dead-busy-means-gone assertions are repeated by the heard-turn test (LIVE, STALE, and GONE for busy pid 14) and the open-tool test (idle goes STALE). | SessionRegistryTest > a turn the daemon served for the session counts as hearing from it, inside the window only |
