# Deleted tests: integrations-providers-antigravity (13)

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/AgyLiveSwitchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a Gemini session reopened with nothing new since is sent only the person's message | **duplicate**: Asserts agy's own turns are never resent; an empty remainder yields no handoff by the same filter. | AgyLiveSwitchTest > back on Gemini after Claude, agy is given only Claude's turns since |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/AgyModelsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an account agy is not signed in to reads as signed out | **duplicate**: A -32000 agy must read as SignedOut, or sign-in and restart never happen. | DesktopOnAgySignInTest > an agy sign-in restarts the daemon before it says so |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/DesktopAcpTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| closing Desktop after success exits cleanly with agy still serving | **duplicate**: MEASURED-REDUNDANT; it only checks the success result subtype after a turn, which the streaming test already asserts before the session stays open. | DesktopAcpTest.kt > a turn streams its thinking and text, ends with a result, and is kept in the transcript |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/DesktopSessionLifecycleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| shutdown racing during SESSION_START emits START strictly before END and never twice | **duplicate**: Same close-during-Opening path, asserting START then END once, record removed and inbox closed once. | DesktopSessionLifecycleTest > shutdown hook during Opening blocks until record removal, inbox close, and SESSION_END finish |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/DesktopSkillsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a typed command stays raw until agy announces its roster | **duplicate**: MEASURED-REDUNDANT; its raw-until-roster branch is the same raw-forwarding path that the native-roster test exercises, and the roster-answered case is covered by the resumed-session test. | DesktopSkillsTest.kt > agy's own command of the same name goes to agy as typed |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/WaitingPeerMessagesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| messages that come during an answer go to agy when it ends, in the order they came | **duplicate**: Asserts peers wait and are delivered afterwards. Two-message FIFO order is Channel behaviour. | WaitingPeerMessagesTest > what the person types during an answer joins it at once, ahead of a message that waits |
| a message that comes while no answer runs goes to agy at once | **duplicate**: Sends a peer message while agy is idle and asserts Delivered plus the prompt text reaching agy; DesktopSkillsTest runs the same idle path and fails on the same break. | DesktopSkillsTest.kt > a peer's message naming a local skill reaches agy as it came, while a typed one expands |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/door/DoorAgyRecoveryAndStopReasonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| non-clean stopReason marks session dead so next turn starts a fresh session | **duplicate**: Same cancelled stop, asserting failure and a second fresh session. | AntigravityDoorTransitionTest > cancelled ACP stop reason mid-stream fails honestly and evicts session |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/skills/ExternalProjectSkillTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| external project skill in a block message with an image keeps the image and refuses the body | **duplicate**: Refusal is shared expansion code; image preservation is covered by the DesktopSkillsTest command-with-image test. | ExternalProjectSkillTest > project skill symlinked outside project and own roots stays in menu by real path and refuses body |
| person's own skills including symlinks stay unchanged in menu, index and invocation | **duplicate**: Its menu, index-path, hint and base-directory expansion checks for own-root symlinks repeat the same realpath and expansion mechanism asserted by the same-project and own-root tests. | ExternalProjectSkillTest.kt > project skill symlinked inside the same project keeps normal description, index and body expansion; ExternalProjectSkillTest > project skill symlinked into person's own roots or an own skill's real folder stays ordinary |

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/skills/SkillParsingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| quoted scalars fold continuation lines and only unescaped quotes close them | **duplicate**: Its escaped-quote and multi-line quoted folding cases are already asserted by the catalog escape test and the quoted-value-below-key parsing test. | SkillCatalogTest.kt > plain continuation and quoted escapes reach metadata with the original body; SkillParsingTest > a value on the line below an empty key is read as quoted, block or plain where it starts |
| a missing closing fence leaves the entire document as body | **duplicate**: A missing closing fence and a fence beyond the cap both assert the same whole-document-as-body fallback with the folder name, so one failure would already be caught by the other. | SkillParsingTest.kt > a closing fence beyond the line cap leaves the entire document as body |
| a YAML comment ends a plain scalar while a hash inside a word or quotes is text | **duplicate**: Its hash-in-word, quoted-hash, name-comment and boolean-case assertions are each already made by the tab-comment test or the value-below-key test. | SkillParsingTest.kt > only a space or tab before a hash starts a comment; SkillParsingTest > a value on the line below an empty key is read as quoted, block or plain where it starts |
