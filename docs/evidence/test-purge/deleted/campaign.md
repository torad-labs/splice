# Deleted tests: campaign (64)

### .campaign/checks/catalog/claude.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| splice claude --json says the window every session on the gateway holds | **duplicate**: Asserts only that the window is positive; a zero or missing window also makes the share-of-window test fail (NaN or Infinity), so nothing new is caught. | claude.test.ts > gw-claude > a turn's counts are the same share of the window the session holds that they are of the model's own |

### .campaign/checks/catalog/documented.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| door-default.md's decisions are gateway mode and the coming removal, not picker rows and no removal | **restates-source**: Greps door-default.md for strings such as CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY and the removal sentence, comparing spec text to itself without touching product behaviour. |  |
| the README, AGENTS.md, the CHANGELOG and the skill's reference say heads go in a coming release, and what replaces them | **restates-source**: Substring-matches one removal sentence and three command names in four docs; it goes red only when someone rewords that text on purpose, never when the product breaks. |  |

### .campaign/checks/catalog/models.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a Claude model is listed by its own Anthropic id, never under a selector beside it | **duplicate**: Asserts literal Claude ids that row 27 already checks for every listed model through idOf, so a model listed under a claude-- selector fails there too. | models.test.ts > gw-models > every model the gateway routes is listed once, in splice claude's order, each id one Claude Code keeps |

### .campaign/checks/catalog/seen.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| every gateway-mode row names the Claude Code version and the day it was seen | **restates-source**: Regex-checks version and date text in a markdown table of spec.md; no product code runs, so it guards documentation layout rather than any behaviour a user or client sees. |  |
| the rows cover discovery, the alias rows, the sign-in screen, the starting model, the window and a head's command | **restates-source**: Checks that six topic words appear in the spec table's question column; it compares documentation text to itself and fails only on an intended rewording. |  |

### .campaign/checks/console-night-deck/accounts.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the old Accounts page's own script and stylesheet are gone | **removed-feature**: Asserts accounts.js and accounts.css no longer exist; it checks a deleted file and exercises no live behaviour. |  |

### .campaign/checks/console-night-deck/compare.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the Compare page and its own files are gone | **removed-feature**: Asserts compare.html, compare.js and compare.css no longer exist; a removed-feature check that exercises no behaviour. |  |

### .campaign/checks/console-night-deck/models.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the Models page and its own files are gone | **removed-feature**: Asserts models.html, models.js and models.css no longer exist; it checks a deleted page and exercises no behaviour. |  |

### .campaign/checks/console-night-deck/requests.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the Requests page and its own files are gone | **removed-feature**: Only asserts requests.html, requests.js and requests.css no longer exist in the console folder; it fails only if the removed page comes back. |  |

### .campaign/checks/console-night-deck/sessions-board.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| Sessions has the shell the prototype has: the right rail and the composer, no left rail | **duplicate**: Calls expectFrame with the same Sessions shell values (railL false, railR true, composer true) that whole.test.ts checks at both widths and both themes. | whole.test.ts > Sessions draws its shell at 1440 and 3840, night and day, without an error |
| the old Sessions page's own script and stylesheet are gone | **removed-feature**: Only asserts sessions.js and sessions.css no longer exist; nothing a person sees changes unless the old page returns. |  |

### .campaign/checks/console-night-deck/settings.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| Settings has the shell the prototype has: no rails, no composer | **duplicate**: Repeats the Settings expectFrame shell check (no rails, no composer) that whole.test.ts already runs at both widths and both themes. | whole.test.ts > Settings draws its shell at 1440 and 3840, night and day, without an error |
| the old Settings page's own script and stylesheet are gone | **removed-feature**: Only asserts settings.js and settings.css no longer exist in the console folder; it goes red only if the removed page returns. |  |

### .campaign/checks/console-night-deck/teams.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| Teams has the shell the prototype has: no rails, no composer | **duplicate**: Repeats the Teams expectFrame shell check (no rails, no composer) that whole.test.ts already runs at both widths and both themes. | whole.test.ts > Teams draws its shell at 1440 and 3840, night and day, without an error |
| the old Teams page's own script and stylesheet are gone | **removed-feature**: Only asserts teams.js and teams.css no longer exist; it cannot fail unless the removed page is restored. |  |

### .campaign/checks/console-night-deck/usage.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the Usage page and its own files are gone | **removed-feature**: Only asserts usage.html, usage.js, usage.css and perf-results.js are absent from the console folder. |  |

### .campaign/checks/console-night-deck/whole.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| tools/console-look, the private-display tool nothing judges with now, is gone | **removed-feature**: Only asserts tools/console-look no longer exists on disk; no product behaviour is checked. |  |
| the console's pages are the six approved pages | **removed-feature**: Lists the console folder's html pages against the SIX constant; its only failure mode is an old page file reappearing, which the route redirect test and the per-page shell tests already cover. |  |
| every stylesheet and script in the console is one a page loads | **removed-feature**: Checks that no unused stylesheet or script is left in the console folder after old pages were deleted; it is a leftover-file check with no user-visible behaviour. |  |

### .campaign/checks/custom/command.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a --settings the wrapper passes is merged into the one overlay, beside splice's picker and /login hook | **duplicate**: Passes the same inline and file --settings through the same overlay merge and asserts the same SessionStart, env, picker and /login assertions; only the command name differs. | overlay.test.ts > cp-overlay > a --settings passed inline and as a file is merged into the one overlay, beside splice's picker and /login hook |
| a wrapper's settings cannot take the session off the door or replace the door's picker | **duplicate**: Sends the same CLAUDE_CODE_USE_MANTLE and modelPicker override and asserts the same door env and picker rows as the overlay test of that name. | overlay.test.ts > cp-overlay > a wrapper's settings cannot take the session off the door or replace the door's picker |

### .campaign/checks/desktop-full/app-on.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| splice desktop says Desktop is on, in app mode | **duplicate**: It only checks deskJson mode is app and on, which the diagnostics app-mode test already asserts in the same way. | df-diagnostics > app mode: not reopened until Desktop asks the door after the change, and both say to quit and reopen it |

### .campaign/checks/desktop-full/claude-picks.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the default model is a GPT-like head's, not Claude | **tests-its-own-stand-in**: It asserts that the default model printed back by turnOn equals the string the test itself passed in, so nothing in the gateway is measured. |  |

### .campaign/checks/desktop-full/live-record.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| every case of the live test has a row, a result and what was seen | **cannot-fail**: It only checks that a markdown spec contains a table row per case; no gateway change can turn it red. |  |
| no case failed | **cannot-fail**: It reads result cells out of the markdown spec record and checks they are not fail; no product code feeds that text. |  |
| every Unknown of the app study is answered in the record | **cannot-fail**: It checks that five fixed phrases appear in the markdown spec, which is documentation text and never product behaviour. |  |

### .campaign/checks/desktop-full/managed-launcher.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| splice desktop's usage names launch | **restates-source**: It only matches the word launch in the help output of desktop --help, a text string with no behaviour behind it. |  |

### .campaign/checks/desktop-full/models.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| Desktop starts a new session on the first row it keeps, so the first row is the door's saved default | **duplicate**: Its first-row label check is already implied by the ordered label comparison in discovery, and its desktopKeeps check is repeated for every row in the filter test. | df-models > discovery lists the terminal picker's rows under their own labels, the saved default first and the rest in the picker's order; df-models > every row passes Desktop's filter: its id reads as Claude, and it carries a tier Desktop knows |

### .campaign/checks/desktop-full/readme.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| README has one section on Claude Desktop, named for the whole app, in place of the Code tab's | **removed-feature**: Its only real content is asserting the old 'Code tab' heading is absent, which checks removed doc text; the presence half is covered by the phrase test. | df-readme > the section explains both modes and the commands a person types |
| README no longer says `splice desktop on` writes into ~/.claude/settings.json | **removed-feature**: Asserts that a stale README sentence and a files-table cell are no longer present, which only pins removed behaviour's doc text. |  |

### .campaign/checks/desktop-full/sandbox.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the wrapper names its commands | **cannot-fail**: Checks for short verb substrings like 'start' and 'stop' in the help output, which incidental text matches, so it cannot reliably go red. |  |

### .campaign/checks/desktop/door.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the door is one address, under /desktop | **duplicate**: Its regex on the address only repeats what every door call already exercises, since those calls would fail if the /desktop address moved. | door.test.ts > desktop-door > a selector runs that model on its head, whichever head it is |
| count_tokens is answered through the door | **duplicate**: It counts tokens against the same door with the same key and asserts the same 200 as the Bearer test it duplicates. | wire-door.test.ts > df-wire-door > the Bearer still opens the door |

### .campaign/checks/desktop/window.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| on declares one window to Claude Code | **duplicate**: It only checks the declared window is a positive integer, which the half-window test already needs to pass with the same value. | window.test.ts > desktop-window > a turn that fills half of its model's window is reported as half of the declared one, on either model |

### .campaign/checks/door/adds-picker.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the picker keeps Claude Code's own models, and any row the launch adds is a signed-in account's model with its command | **cannot-fail**: With head-catalog the launch adds no picker rows, so added() returns null and the test returns right after its until, which only waits for the lane to list the astra model that test 324 already checks. | adds-picker.test.ts > adds-picker > splice claude --json lists the added models on the head lane, and names the head left out with the reason |

### .campaign/checks/door/adds-turn.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| count_tokens for a selector is answered by its head, with a count | **duplicate**: It only checks count_tokens returns 200 and a positive count for one selector, which the adds-window count test already asserts for two selectors through the same count route. | adds-window.test.ts > adds-window > count_tokens answers in the same measure: the same text is four times the share of a window a quarter the size |

### .campaign/checks/door/deprecated.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the launch of a head's command says head commands are deprecated and how to move to the door | **duplicate**: It asserts the launch notice of a head command says deprecated and names the door move, which test 328 asserts for the same notice text, and 327 covers the wording. | adds-says.test.ts > adds-says > with no claude head and claude not on the door, the same notice says splice claude door comes first |

### .campaign/checks/door/lane.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a session that has picked nothing runs the model the lane says it starts on | **duplicate**: It asks a fresh session for its launch-set ANTHROPIC_MODEL and checks the reply, while the picker test checks the same default-model first turn and also the backend's record of it. | picker.test.ts > door-picker > a session starts on the first signed-in account's model, and its first turn runs there |

### .campaign/checks/door/picker.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a key head's declared model runs when picked | **duplicate**: It sends the borealis large model to borealis and checks its reply, the same routing that the lane test already asserts for borealis small through the same door and head. | lane.test.ts > door-claude-lane > a model's selector runs it on its head, through the one address |
| nothing of the picker is written into the person's settings file | **duplicate**: It asserts modelPicker and model are undefined in the settings file, the identical check in adds-picker that runs on the same settings path. | adds-picker.test.ts > adds-picker > nothing of the picker is written into the person's settings file |

### .campaign/checks/door/share-only-docs.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| no page a person or an agent reads offers an address per command, ?auth= or ?models= | **removed-feature**: It only greps README, wiki, skill references and the example TOML for ?auth=, ?models= and per-command share-port addresses, asserting that removed text is absent. |  |
| door-network.md no longer says one command's address still works or an older box is added per command | **removed-feature**: It asserts door-network.md no longer contains the sentences Nothing is removed, added as before, or the claudex still works line, which checks only deleted doc text. |  |

### .campaign/checks/gateway-no-heads/docs.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| door-default records the decision, with the selector, the alias table and the provider's values | **restates-source**: Only checks that door-default.md contains fourteen literal phrases such as model_slots and splice status; it goes red only when someone edits those doc words on purpose. |  |
| the README's provider section says a provider needs no head and how its models are named | **restates-source**: Only checks that the README provider section contains three literal phrases copied from the doc; no behaviour a user would notice is asserted. |  |
| the splice skill's reference documents the alias table and the provider's values | **restates-source**: Only checks that the splice skill reference contains four literal config keys and selector strings; it compares text to the words the author wrote, not to any behaviour. |  |

### .campaign/checks/gateway-no-heads/lanes.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| serving the providers opens no port: the daemon listens on its control port alone | **duplicate**: Asserts listening(s) equals only the control port, the same check as turns test 438 which runs after turns and would also catch a port opened at boot. | turns.test.ts > gnh-turns > the turns ran in the daemon itself: no port was opened for a provider, nothing listens but the control port |

### .campaign/checks/harness/getter-default.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the spec's table gives the default, from gathers measured on real work, and it is no shorter than the slowest | **duplicate**: It only parses the spec table and compares its number to a constant; the behaviour it describes (a 101 s gather placed, an endless one ended at the default) is asserted by id 473, so a shorter default fails there. | getter-default.test.ts > getter-limits: the default time limit > with no timeout_s, a gather as slow as the slowest measured is placed, and one that never ends is ended at the table's limit |

### .campaign/checks/modes/catalog.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a tool without its description file is a finding that names the file | **duplicate**: It breaks modes/echo by removing say_back.md and checks the finding names it, which the 'every finding is listed at once' test already asserts with the same removal and the same expectation. | catalog.test.ts > modes-catalog > every finding is listed at once: a missing file, a listed tool with no files and a handler that is not the class found |

### .campaign/checks/modes/module.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| copying the template touches nothing outside its own new folder | **tests-its-own-stand-in**: It asserts git status after the test's own Tree.copyMode helper wrote files; the helper only writes into modes/echo by construction, so no product code is exercised and nothing a user would notice can turn it red. |  |

### .campaign/checks/reply-stream/docs.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| docs/live-reply.md describes the route, its events and their fields | **restates-source**: Only checks that docs/live-reply.md contains listed literal words like '15 s' and '401'; it fails when prose is reworded, which no user or operator notices. |  |
| the console page's control plane section links the page | **restates-source**: Only checks that docs/wiki/console-and-sessions.md contains the string docs/live-reply.md; a missing link is a doc edit, not a behaviour a user or operator meets. |  |

### .campaign/checks/server/remote-sync.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| refreshing again with nothing changed changes nothing | **duplicate**: Its only assertion re-reads the command list that the preceding refresh test already asserted, after a second refresh that changes nothing. | remote-sync.test.ts > remote refresh &lt;server> links a command the server starts offering and unlinks one it drops |

### .campaign/checks/server/restart-docs.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the command list names --wait on restart and upgrade, and restart no longer says it waits | **restates-source**: Asserts that README/wiki sentences contain literal wording; it goes red only when someone edits that doc line on purpose, not when behaviour breaks. |  |
| the upgrade guide says the upgrade hands over at once and --wait waits, with no default 30-minute wait for turns | **restates-source**: Asserts literal upgrade-guide wording and a table row; it checks doc prose, not any behaviour a user or operator experiences. |  |
| Long-session reliability names the one wait kept by default, and --wait and ?wait=1 | **restates-source**: Asserts specific words like slot and Muse appear in a README section; a doc wording edit turns it red with no behaviour change. |  |
| the CHANGELOG's Unreleased section has the change | **restates-source**: Asserts the CHANGELOG Unreleased section contains the strings splice restart and --wait; it is a doc-text copy check. |  |
| the v0.4.0 spec's upgrade wait carries the change | **restates-source**: Asserts the v0.4.0 spec file contains the literal string --wait; nothing in the product reads that spec. |  |

### .campaign/checks/server/restart-skill-docs.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| cli.md lists --wait for restart and upgrade, and its restart section says what happens now | **restates-source**: Asserts cli.md table rows and section wording contain literal strings; it checks documentation text rather than any behaviour. |  |
| operations.md's restart section says what finishes and names --wait | **restates-source**: Asserts operations.md section contains literal words like finish and --wait; a doc edit alone makes it red. |  |
| reliability-mcp-install.md no longer says a restart first waits for compactions unless --now | **removed-feature**: Only asserts that an old sentence about restart waiting is absent from reliability-mcp-install.md, a doc line that was removed. |  |
| heads-and-backends.md no longer tells the manager to say a restart cuts every turn | **removed-feature**: Only asserts an old sentence telling the manager to say a restart cuts every turn is absent from heads-and-backends.md. |  |
| the manager's CLAUDE.md says what a restart does now | **restates-source**: Asserts a removed sentence is absent and a bullet contains the word finish in the manager CLAUDE.md; a doc-text check only. |  |

### .campaign/checks/signin-e2e/accept.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| CONTRIBUTING's Releasing section says the sign-in check runs, and how to run it alone | **restates-source**: It asserts that CONTRIBUTING.md contains the literal command text, so it goes red only when that doc line is edited on purpose. |  |
