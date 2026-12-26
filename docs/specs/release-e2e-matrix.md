# Splice release E2E matrix

**Design, not a release result.** Can someone install Splice, change something they care about, and still
use it after a reload, restart or upgrade? Start with [Console acceptance](web-console-acceptance.md)
(Q3, Q4, Q8 and Q26 for Accounts) and the shipped [account](../wiki/providers-and-accounts.md) and
[configuration](../wiki/configuration-reference.md) contracts. A request reaching a route is not the outcome.

## Baseline: what the Accounts walk found before the fixes

Exploratory runs used packaged Splice, Chromium, a temporary home and a real Console key. The browser drove the served
page against synthetic sign-in, quota and inference fixtures. A and B below are distinct
synthetic identities. The test upstream distinguished them by the credential it received, not by a name
on screen. These observations are not a run of the release suite or a diagnosis of any one live login.

| Reproduced failure | What happened | What distinguishes it |
| --- | --- | --- |
| **Add login replaces A** | With A still signed in, adding B through the right rail on ChatGPT, Grok, Kimi and Muse left one credential-present row after reload. A served before, B after. Claude kept both. | [Add and reauthentication](../../app/src/main/resources/console/deck-accounts.js) are different intents. Add sends no label; [OAuth account selection](../../integrations/oauth/src/main/kotlin/splice/oauth/OAuthAccountFiles.kt) assigns an unlabeled login to the primary file, even when occupied. |
| **Rename rejects ordinary names** | `Work Team` persisted for ChatGPT and stored Claude. Grok, Kimi and Muse first logins rejected it with 400, accepted `work-team`, then rejected `Back Up` in the rail. | The first two had refs. The others went through [primary.name](../../integrations/oauth/src/main/kotlin/splice/oauth/OAuthPrimaryAccount.kt), which validates display metadata like a lowercase filename. Test by identity shape, not provider name alone. |
| **Refresh submits an unfinished name** | A sign-in notification removed focus and ended editing on all five profiles without Enter or a user click. ChatGPT and Claude saved the draft; the other three rejected it and lost the draft. Advancing the browser clock past the one-minute refresh reproduced both outcomes on ChatGPT and Grok. | The roster redraw replaces the editable element. Its blur handler submits. A legitimate user blur and replacement by a background read are different events. |
| **Move to the top fails with an empty native slot** | Two stored Claude logins plus a signed-out native slot: 400, order unchanged after reload. Submitting just the two stored selectors to the same route returned 200 and saved the order. | The page included the place label `claude` in an order whose pool listed `claude-code` and the two stored selectors. A visible row need not be a pool member. |
| **Unavailable actions are offered** | An API-key row denied both rename and removal but its menu offered both. The empty native Claude slot denied Rename but offered it. | The menu and inspector construct actions independently of [row capabilities](../../features/accounts/src/main/kotlin/splice/accounts/pool/AccountRowManagement.kt). This does not establish that a forbidden write succeeded. |

**Controls that worked.** On all five profiles, signing out the only owned login through the menu made
the old credential unusable after reload. The first OAuth slot remained, signed out; the stored Claude row
disappeared. Signing in again through Add served B, never A. Removing only B from a Claude pair left A
working. **Use now** switched the next turn B → A on two stored Claude logins with synthetic quota
and an independently seeded ChatGPT pair. Moving B first in an unpinned ChatGPT pair survived reload.
With A pinned, saved order B,A and effective order A,B were both correct.

**Why the old tests missed this.** The [lane](../../tools/console/accounts.test.ts) and
[rail](../../tools/console/accounts-other-providers.test.ts) tests recorded requests against a
[stub](../../tools/console/deck-stub.ts) that returns success for unmapped writes. Their four-character
refs cannot pass the real eight-hex validator, and the roster never changes. The packaged
[sign-in journey](../../tools/e2e/src/commands/signin.ts) removed A through management before adding B,
did not require a successful removal, and could substitute a management key when Console access failed.
It proved a subsequent turn used B, not that A survived Add, nor that the person could sign out.

### Integration contract

- The [auth scheme](../../core/src/main/kotlin/splice/core/topology/AuthKind.kt) selects the login
  allocation policy. The gateway advertises `account_login` as `add`, `sign_in` or absent/null. The
  Console sends an explicit Add intent, never a guessed file label. Individual interactive exchanges
  and credential ownership stay in the integration.
- Account rows advertise `can_rename`, `can_remove`, a ref or edit target, and an optional login place.
  An edit target is not a rotation selector. The pool supplies reset labels and effective membership.
  A display-name edit does not relabel files. Mock a previously unknown scheme in the browser to
  exercise these distinctions without relying on provider identity.
- The packaged sign-in journey now exercises real Rename, reload and Sign out as the Console user.
  An occupied account is a separate scenario: the daemon regression exercises the allocation path,
  and a five-profile disposable run verified both credentials could still serve after Add. That
  five-profile occupied-slot run is exploratory, not part of the permanent sign-in command.

## Two kinds of coverage

1. **Which installation am I using?** Keep the [existing generator](../../tools/e2e/src/matrix/pict-generator.ts).
   It pairs footprint, config layout, shell, system policy and surface. The current report selects **26**
   rows from **856** legal combinations and covers **170/170** reachable pairs. That is generated
   coverage, not 26 passes. The four surfaces are installation/door, Desktop, Mods/UI and doctor/uninstall.
2. **Did my action work?** Run the journeys below on the packaged application in a canonical disposable
   home. Use explicit cases for identity, ownership and transitions that can cost a user data. Vary cheaper
   inputs at the route or browser level. Cross an action with a host only where **the host can change
   its result** (H1–H6). Do not multiply every menu item by 26 or treat a stubbed page as a release run.

A journey records **seed → act as the user → read independently → disrupt → use again**.
Use a fresh page or CLI process for persistence, the actual next turn for routing, and another
unchanged account, route or home as the control. A refusal needs a visible reason and unchanged state.
A reload proves more than an optimistic UI, but it does not prove survival of process death.

## Accounts: first implementation slice

Use the [registered profiles](../../tools/e2e/src/lib/signin-registry.ts) and
[loopback stand-ins](../../tools/e2e/src/lib/signin-standin.ts) in the existing sign-in command. Drive
Playwright through the actual page, with Console authority only. Keep management for fixture setup and
explicit API controls, never as a substitute for the action. Simulate usage as well as inference: a
failed quota read can mark a usable synthetic login as needing sign-in. Wait for the actual roster or
visible transition, not network silence; the Console can keep connections open.

| ID | Seed and action | Required observation |
| --- | --- | --- |
| A1 | Empty → sign in A → **Add** distinct B without removing A, for each of the five profiles. Exercise the provider rail where present and the top-level picker. | First login works without an existing primary. After Add, two distinct usable logins survive reload and any required rediscovery; each can serve a turn. The first login is never silently replaced. If activation needs a restart, the page says so. |
| A2 | On A, **Rename** with mixed case and spaces from the menu; use the inspector or rail for a second name. Run on a verified ref and an unverified primary, then an added login without a ref. | The trimmed name agrees on Accounts, a fresh roster and the next attributed request. B, credential selection, order, pin and quota ownership do not change. A blank field or Escape keeps the prior name; an intentional blur saves it. |
| A3 | Type part of a name; advance browser time across the poll, dispatch a sign-in completion, or finish a read begun before editing. | Draft, selection and focus survive for the same identity; no premature persistence. Finish typing and save, or cancel and reload. If the identity disappeared, never apply the draft to its replacement. |
| A4 | Seed API-key, shared vendor file, provider without a head, native and stored rows. Include a native and pool label collision. Check menu and inspector, including during sign-in. | Offer only permitted actions, independently for rename and removal. A verified alias can be writable while removal is not. Direct unsupported or ambiguous edits are refused; neither the shared file nor the other target changes. |
| A5 | Two selectable logins, with and without a native placeholder. Move B first by menu, drag or keyboard; repeat with A pinned. | Saved order survives reload and daemon restart. Only pool selectors participate. A fresh unpinned session chooses B; A's pin still wins until released. A rejected order restores the prior view and policy. |
| A6 | **Use now** on B then A; repeat for a whole-login hold and a model-only hold. | The next eligible turn uses the selected credential and the pin survives restart. A fully held or missing login cannot be promised. A model-specific hold does not exclude usable models. |
| A7 | Sign out B, then the last owned A, reload, sign back in. Also cancel, expire or refuse a pending login. | Only the intended login leaves service; no new turn can use a removed credential. Keep signed-out slots distinct from removed rows. A new sign-in works. Cancellation cannot later refile the login. |
| A8 | Switch after a quota limit, inspect usage and reset time, cancel a reset then confirm one against a synthetic provider. | Session, Requests and Accounts agree on the serving identity and reason. Cancellation spends nothing; confirmation changes only the intended allowance. No live plan reset. |

Keep **A1 and A7 separate**: first prove addition while occupied, then prove replacement after removal.
Independently seed an existing pair for A5–A7 so an Add bug cannot hide switch, order or removal bugs.
For A2, a display name is not a credential filename. Keep strict selector validation on file moves and
use fixed-location metadata for display text. Test 48/49 characters, Unicode, whitespace, controls,
duplicate labels, reserved selectors and path-like input at the real route/storage boundary. A blank
ref-name API value clears the choice; a blank editor does not. Never derive a filename from display text.

For longer sequences, model A/B membership, aliases, saved order, pin and availability independently
of the UI. Generate legal short sequences of add, rename, switch, remove, refresh and restart against
the real routes; shrink failures and retain the seed. A failed command leaves the model unchanged.
Keep the named browser journeys even when a generated sequence covers the same transitions.

## Convention, overrides and continuity

Plant different harmless markers at candidate locations **before** starting any process. Predict the
winner from the contract, not from the production resolver. Check the launcher, CLI and running daemon
agree on the served endpoint and state. Remove the winning input and start fresh to expose the next one.
Do not set the very variable being discovered just to isolate the test.

| ID | Required crossing | Evidence |
| --- | --- | --- |
| H1 | Clean install with no selectors, then custom XDG and an explicit `SPLICE_CONFIG` competing with it; include blank variables and a minimal PATH. | Explicit file beats XDG, then the conventional home. Launcher and Console reach the model from the winning file. An invalid selected topology reports the error rather than booting another one. |
| H2 | Fresh, legacy-only, empty new root plus keyed legacy root, both populated. Set competing TOML `state_dir` with `~/`, `SPLICE_STATE_DIR`, then `CLAUDEX_STATE_DIR`. Rename A and restart. | Usable TOML wins, then modern env, then legacy env, then layout adoption. Only the chosen root changes, the alias returns, and no second identity is minted. Include an adopted root with a redundant or symlinked selector outside the automatic-adoption rows. |
| H3 | Change a live setting globally and on one route. Compete with a saved value, env and a route override. Change a restart-only port. Restart, then remove overrides. | A real request reflects the winning value, and the sibling route stays correct. A global runtime change outranks env until restart; its saved copy then falls below env. Route overrides still win. An unsaved change reports that fact. The listener moves only at restart. |
| H4 | Real Linux user manager: same-state shell versus foreign state or port, active stream plus queued turn, and a candidate that cannot start. Also exercise a standalone owner. | Matching managed restart drains correctly and the successor answers. A foreign collision refuses without disturbing the owner. No second daemon or lost queued turn. Rollback serves the original artifact and resumes the session. |
| H5 | Desktop on → launch → change login/model → relaunch → off. Include locked policy, existing user configuration and linked Java. | The chosen model works through the Desktop door. Terminal credentials and user-owned settings survive. Locked policy refuses without edits. On an untouched profile, off restores the original bytes. Use a disposable macOS host for real system locations. |
| H6 | Published previous stable → candidate, legacy installer → candidate, same-version recut, rollback, uninstall. Seed supported accounts, order, settings and a session using the old version first. | Compare the running artifact, not just the version string. The old session resumes, the same login serves and supported settings survive. Rollback is usable. Uninstall removes only owned artifacts. A recut or fabricated old layout cannot prove cross-version migration. |

Keep the [environment](../../tools/e2e/test/env-e2e.test.ts) and
[fresh-user](../../tools/e2e/test/fresh-user-e2e.test.ts) fixtures for installer branches. Use
[convention cells](../../tools/e2e/test/convention-matrix.test.ts) for discovery,
[private systemd](../../tools/e2e/test/systemd-supervisor-e2e.test.ts) for ownership and
[macOS host tests](../../tools/e2e/test/macos-host-conventions.test.ts) for platform behavior.
Extend the [existing Docker upgrade runs](../../.github/workflows/e2e-docker.yml) and
[recut rehearsal](../../tools/e2e/test/published-recut.test.ts) rather than simulating a previous
release with a renamed candidate. A portable run with redirected paths is not a native host result.

## Other journeys to cover

| User action | Outcome beyond the write |
| --- | --- |
| Add a provider, rotate/remove a synthetic API key, choose a model | Discovery agrees on both doors. A real turn reaches the chosen provider with only the new credential; removal makes it unavailable and leaves its neighbor usable. |
| Change a project instruction, mode, Mod or MCP tool | The intended next turn or tool call changes, a sibling project does not, and undo restores the previous behavior. Include refusal, reconnect and an actual rendered Mod result. |
| Resume or stop a session, change team membership | A fixture client observes the right session and transcript, only the intended turn stops, and re-opening shows the right team. No success terminal for an interrupted stream. |
| Inspect a failed or limited turn and export diagnostics | Status, timing, attribution and totals match the synthetic upstream. Missing history is marked incomplete. The export contains no synthetic secret markers. |
| Open Console with expired access or a restricted role | Reauthenticate or show the refusal without changing the resource. A read-only identity cannot silently become an operator. |

## Execution and release decision

- **While editing:** use real Kotlin route tests for input and ownership boundaries. Keep stubbed
  browser cases for interactions and forced errors, with valid identifiers and changing readbacks.
  Move their claims about persistence or selection to the packaged journeys.
- **On relevant changes:** exercise one ref-backed and one no-ref login, an occupied primary and a
  mixed native/stored pool. Reuse the candidate jar, with isolated homes, browser contexts and
  loopback services. Serialize profiles sharing callback ports unless each owns its network namespace.
- **Before release:** exercise all registered profiles and required ownership shapes, all legal host
  rows and H1–H6 on capable hosts. Run the additional journeys against shipped surfaces. Reuse the
  [gate ladder](../../tools/gate/config/ladder.json) and [release acceptance](../../tools/release/src/commands/accept.ts);
  extend their existing results rather than adding a second release runner.
- **Report separately:** generated pairs; rows actually run by host/isolation; user journeys passed,
  failed, blocked by a prerequisite, or not run. Record case ID, artifact fingerprint, synthetic profile,
  seed, failing transition, expected and observed outcome. Never include tokens, login URLs, personal
  names or credential files. An explicit unsupported combination has a reason and, where reachable,
  a refusal test. A skipped required capability is missing evidence, not a pass.

**Release recommendation:** hold until the five reproduced behaviors above are corrected and the
corresponding packaged journeys pass. The remaining cases are a coverage plan, not a count of broken
features. An aggregate score cannot compensate for replacing a login or losing a user's state.

Design references: [PICT constrained pair coverage](https://github.com/microsoft/pict),
[Docker's disposable desktop environments](https://www.docker.com/blog/how-we-test-docker-desktop-with-wsl-2/),
[OpenShell continuity testing](https://github.com/NVIDIA/OpenShell/blob/main/TESTING.md) and
[Aperture CLI compatibility testing](https://github.com/tailscale/aperture-cli/blob/main/docs/testing.md).
