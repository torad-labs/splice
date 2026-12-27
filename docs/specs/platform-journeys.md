# One installation across the CLI, launcher and Console

A person who changes one setting should still reach the same accounts, keys and conversations
from every entry point. A second installation must remain independent. The original review found
two parts of Splice selecting different directories from the same shell, and a release test that
could report recovery when the replacement never started. Those descriptions are kept below as
**historical findings**; the sections marked *Now* describe the implementation on `main`.

For 0.8.0 the installer checks the candidate before changing live files. A configuration refusal offers one backed-up repair and a fresh boot check; a pipe gives the terminal command instead. Optional seatd must be verified before it can run, but a declined download does not block Splice. Exercise both paths with a disposable HOME and the loopback release server.

**Decision:** give each choice one implementation. Give the caller the result it needs, not all the
inputs to make that choice again. Test the result through a different interface.

**Scope:** source review of `feat/complete-e2e-matrix` at `8164fe01e7` over `b3a005a2a1`, plus the
slices that followed it, merged in #1213 (Dec 21, 2026). This is a design and an account of changed code. It is
not a report of runtime failures, and **it records no passing build, test or release.** A case's
existence in the plan, the ladder or a test file is **not** evidence that it ran; only a receipt
bound to the candidate, plan and artifacts is (see [Release evidence](#4-make-the-release-result-auditable)).
The [release matrix](release-e2e-matrix.md) owns the full journey inventory.

[Status](#implementation-status) · [Architecture](#architecture) · [Findings](#release-critical-findings) ·
[Shared code](#shared-mechanisms-worth-extracting) · [Journeys](#execution-design) ·
[Enforcement](#preventing-regressions) · [Rollout](#delivery-order) · [Limitations](#known-platform-limitations)

## Implementation status

| Slice | Owner now | What the added cases prove |
| --- | --- | --- |
| Config and key location | [`ConfigPaths.topology`](../../integrations/storage/src/main/kotlin/splice/storage/config/InstallPaths.kt) selects the file for [TopologyLoader](../../integrations/topology/src/main/kotlin/splice/topology/TopologyLoader.kt) and [KeyStore](../../integrations/storage/src/main/kotlin/splice/storage/config/KeyStore.kt). The [architecture law](../../quality/architecture/src/test/kotlin/splice/quality/EnvVarsDocumentedLawTest.kt) allows one direct `SPLICE_CONFIG` reader. | **H1a:** a CLI key write and a Console replacement land beside the selected file. A turn after each write reaches the selected provider with that credential; the other profiles stay unchanged. |
| Launch target and ownership | [`LaunchTargets`](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/LaunchTarget.kt) derives state and port from one topology. [`RestartCommand.ensureLaunch`](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/RestartCommand.kt) is the only path from the wrapper that can start or replace a service. On a broken config it may reuse an owned, matching-version listener with a readable key, never stop or start one. | **H2a:** a commented `[daemon]` header with custom state and port, plus a conflicting legacy selector and a competing listener on 3096, yields one agreed listener and state; losing roots are unchanged. |
| Warm discovery | [`WarmLaunch`](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/WarmLaunch.kt) records a launch hint; `warm_location` in [splice-launch](../../app/src/main/dist/bin/splice-launch) reads it. | No dedicated journey case yet. The packaged launcher's [launch check](../../tools/release/src/lib/launcher/launch.ts) covers a matching hint and its misses against a stand-in daemon. One loopback timing measured a 717 ms median, which is not a latency guarantee; see [limitations](#known-platform-limitations) and [warm discovery](#warm-discovery-and-fallback). |
| Live settings | Existing Knob and ConfigService precedence. | **H3a:** two providers, a global change, a route override and a port edit; effective values before and after restart, and the port moving only on restart. |
| Managed handover and upgrade | [Systemd cells](../../tools/e2e/test/systemd-cell.ts) and [scenarios](../../tools/e2e/test/systemd-supervisor-e2e.test.ts). | **H4a, H4a.gemini, H4a.stale, H4a.queued:** compatible handover (ordinary heads and live Desktop Gemini Door chat with successor resume), foreign refusal, queued turn served once. **H4b.reject/auto/manual**, with and without sockets: refusal before activation, automatic restoration after a failed start, and manual rollback are separate scenarios. |
| Continuity | [Wire client](../../tools/e2e/src/matrix/real-wire-claude.ts) replays the saved transcript. | **H6a, H6a.recut:** a resumed session carries a marker the follow-up did not repeat; a fresh session with the same prompt does not. **H6a.published-upgrade:** the same on the [Docker upgrade](../../tools/e2e/docker/upgrade_064_receipt.ts) against a published predecessor. |
| Desktop and peers | [DesktopProfiles](../../integrations/claude-code/src/main/kotlin/splice/client/desktop/DesktopProfiles.kt), [UserHome.codexDir](../../core/src/main/kotlin/splice/core/config/UserHome.kt). | **H5a, H5a.codex-blank, H5a.codex-explicit:** only eligible profiles change; a blank home attaches the default, an explicit home attaches that home. |
| Accounts and Mods | [signin](../../tools/e2e/src/commands/signin.ts), [mod client](../../tools/e2e/test/mod-client-e2e.test.ts). | **A1.\<profile\>, A7.\<profile\>:** Add keeps both identities serving; replacement happens only after removal. **M1:** a rendered action changes the next read and a disabled Mod collects nothing. |
| Release evidence | [journey-results](../../tools/e2e/src/matrix/journey-results.ts), [journeys](../../tools/gate/src/ci/journeys.ts), [runner](../../tools/gate/src/ci/runner.ts), [accept](../../tools/release/src/commands/accept.ts). | The plan owns the expected case set; a missing, duplicate, stale, blocked or failed case leaves the claim unproven. |

The CLI gains `splice target --json` (used by the [live heads probe](../../tools/e2e/src/commands/heads.ts), which no longer starts a daemon), which prints `{"stateDir": ..., "controlPort": ...}` from
the selected topology. It installs no starter file, discovers no service and offers no repair, and it is
read-only: nothing it prints authorizes a later stop. An unreadable topology exits with the config-refusal
status instead of reporting another daemon. `splice target --lines` is the private two-line form
(port, then absolute path) that the shell reads as data, never as shell text.

## Architecture

**Figure 1. Where decisions move.** An arrow means “asks for a result”, not a new Gradle
dependency. The lower path is an independent observation of what the person actually got.

```text
Before (historical): three interpretations of the same installation

  CLI / daemon  ──► topology loader ───► config A
  key command   ──► key path lookup ───► keys in B
  shell launcher ─► two TOML readers ──► state A, port B

Now: share the decision, not the test's expected answer

  CLI / Console / launcher                 diagnostic tools
            │                                    │
            │ launch or change                   │ read only
            ▼                                    ▼
  Lifecycle owner ──────────────────────► Effective target
     │                                      │
     │ checks current owner                 ├─ config file + sibling keys
     │ and acts in one operation            ├─ state root + origin
     │                                      └─ effective port + origin
     ├─ managed unit  ──► hand over or restart
     ├─ standalone    ──► act on the identified process
     └─ collision     ──► refuse, leave both installs alone

  Independent E2E path
  Seed A and B ─► use public command or UI ─► observe actual listener,
                                            account and files in A and B
```

The lifecycle path is for actions that can change a running service. Reading a key does not start
a daemon. A probe can display a location or report that nothing is listening; a previous probe's
answer never authorizes a later stop. A healthy unrelated gateway is not a match.

### Warm discovery and fallback

The wrapper keeps the common launch cheap without owning any decision that can change a service.

1. **Warm path (discovery only).** After the JVM has resolved a launch and the daemon answered,
   `WarmLaunch` writes `launch-target` in the state directory (owner-only; one line: the serving PID,
   the port and two digests of the config files; no configuration text). A later launch reuses it only if
   every selector (`SPLICE_CONFIG`, `XDG_CONFIG_HOME`, state, port aliases, jar, share directory and
   supervisor unit) is unset, the default config and the state's saved settings still match their digests,
   the launcher record agrees with the home, and `/health` reports this build **from the same PID**.
   It then skips the JVM and goes straight to the handshake.
2. **Fallback (authority).** Any miss, including a missing or malformed hint, a changed file, a different
   process or a stale version, runs `splice ensure-launch` on the installed jar. That is the lifecycle
   owner: it resolves the target once, picks the managed or standalone route, refuses a foreign or
   colliding owner, and prints the port and state directory as two lines. The shell reads them as data.
3. **The hint is never a stop authorization.** Replacing a stale daemon happens inside the JVM, bound to
   the PID it first observed; if another process now answers, nothing is restarted.
4. **Login and diagnostics** never use the warm path. Pre-boot discovery uses `splice target --lines`,
   which is read-only.
5. **The daemon entry asks no one.** `splice-launch daemon` starts the daemon's JVM and no other. The daemon
   points its heap dump and GC log at the state it resolves itself (`DaemonJvmLogs`), so a `splice.toml` it refuses
   is refused by the daemon with every finding listed, and `splice start` reads its port from `LaunchTargets` and,
   when that read fails, runs the daemon here to say why instead of starting a unit on a guessed port.

### Decision owners and precedence

The names below describe responsibilities, not a global singleton. Resolve a coherent set
of inputs per operation. A new operation may observe a config edit, a replaced process or a different
profile. Do not cache authority across those boundaries.

| Decision | Owner and output | What the caller stopped doing |
| --- | --- | --- |
| Config and key files | [`ConfigPaths.topology`](../../integrations/storage/src/main/kotlin/splice/storage/config/InstallPaths.kt) in `:integrations-storage` returns the chosen file; keys sit beside it. | Topology and key callers no longer independently interpret the environment. |
| State and startup port | [TopologyStatePaths](../../integrations/topology/src/main/kotlin/splice/topology/TopologyStatePaths.kt) via [`LaunchTargets`](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/LaunchTarget.kt), using [StatePaths](../../integrations/storage/src/main/kotlin/splice/storage/config/StatePaths.kt) and [ConfigService](../../integrations/storage/src/main/kotlin/splice/storage/config/ConfigService.kt). | The shell's two TOML readers and port alias logic were removed from [splice-launch](../../app/src/main/dist/bin/splice-launch). The launcher and the live heads probe read `splice target`. |
| Permission to change a service | [SupervisedStart](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/SupervisedStart.kt), [DaemonLaunch](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/DaemonLaunch.kt) and `RestartCommand.ensureLaunch` own the route and action. | The shell no longer infers ownership from selector presence, cold-starts a daemon or sends service-wide shutdown to replace a stale one. A [standalone stale replacement](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/DaemonStop.kt) is cooperative only and is refused if the process has no identifiable PID. |
| Login identity and available actions | The [auth scheme](../../core/src/main/kotlin/splice/core/topology/AuthKind.kt) chooses how to allocate a login; [display names](../../core/src/main/kotlin/splice/core/auth/AccountDisplayName.kt) are not selectors. Rows advertise supported actions and stable targets. | Console no longer infers identity from a display name or treats Add as reauthentication (see the [release matrix](release-e2e-matrix.md#integration-contract)). |

There is **no universal precedence list**. For example, an environment port can beat TOML, but
a usable TOML state directory beats the state environment variable.

| Input | Winner, highest priority first | Important boundary |
| --- | --- | --- |
| Config file | Nonempty `SPLICE_CONFIG` → nonempty `XDG_CONFIG_HOME` plus `splice/splice.toml` → home plus `.config/splice/splice.toml`. | Expand the explicit file with the existing home helper. Empty means unset; do not trim away spaces in a real path. Invalid selected config must not silently boot another profile. |
| API keys | `keys.toml` beside the **selected file**. | An explicitly relative file may intentionally resolve in the working directory. An empty variable must not have that effect. Do not import stray keys found in a project directory. |
| State directory | Usable TOML `daemon.state_dir` → `SPLICE_STATE_DIR` → `CLAUDEX_STATE_DIR` → existing layout adoption. | Preserve legacy state in place. An empty current root must not mask a keyed legacy root. “Unreadable” is not proof of absence. |
| Startup control port | [First nonempty alias](../../core/src/main/kotlin/splice/core/config/Knob.kt) (`SPLICE_CONTROL_PORT`, then `CONTROL_PROXY_PORT`) → saved value **in that state** → TOML → default 3096. | Resolve state before reading saved settings. Test each alias and conflicting layers, not just an isolated override. |
| Runtime setting | A live global change may supersede the startup value; a route override remains scoped to its route. | A saved change competes with the environment again on restart. A restart-only port does not move the live listener immediately. See [H3](release-e2e-matrix.md#convention-overrides-and-continuity). |

**Worked example.** In a private guest, put one synthetic provider under the home default and
another under a custom XDG root. Export an empty `SPLICE_CONFIG`. In the XDG file put
`[daemon] # work`, `state_dir = "~/work-state"` and `control_port = 4101` on separate lines.
Give that state a saved port of 4102, set the environment port to 4103 and leave another isolated
listener on 3096. The wrapper and CLI should reach 4103. Across fresh launches, removing the
environment and then the saved setting should expose 4102 and 4101 in order. The key remains
beside the XDG file throughout. The listener on 3096 must never receive the fixture turn.
This one example crosses choices that a pairwise generator cannot put in a single layout value.

## Release-critical findings

### Configuration and credentials could separate (historical finding; fixed locally)

**Original finding.** `TopologyLoader.configPath` treated an empty override as absent, while
`KeyStorePath.defaultPath` tested only for null. With an empty `SPLICE_CONFIG` the latter yielded a relative
`keys.toml`; with `SPLICE_CONFIG` absent and an empty `XDG_CONFIG_HOME` it yielded `splice/keys.toml`.
The topology still used the normal configuration. The discrepancy affected both
[CLI key writes](../../features/setup/src/main/kotlin/splice/setup/auth/KeyCommand.kt) and
[Console key storage](../../app/src/main/kotlin/splice/app/control/ConsolePortsWiring.kt);
[peer settings](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCall.kt) also inherit the key's parent.

**Now.** [`ConfigPaths.topology`](../../integrations/storage/src/main/kotlin/splice/storage/config/InstallPaths.kt) sits in `:integrations-storage`,
using [UserHome](../../core/src/main/kotlin/splice/core/config/UserHome.kt), and both `TopologyLoader.configPath`
and `KeyStorePath.defaultPath` delegate to it. An empty variable counts as unset; a nonempty path with spaces is kept;
an explicit relative path stays relative. Siblings derive from the selected file. Nothing is migrated: a key an older
version wrote into a working directory is not imported (see the
[configuration reference](../wiki/configuration-reference.md#locations-and-precedence)). The architecture law now
fails a second direct `SPLICE_CONFIG` reader or a missing owner. Covered by
[KeyStoreTest](../../integrations/storage/src/test/kotlin/splice/storage/config/KeyStoreTest.kt),
[TopologyStatePathsTest](../../integrations/topology/src/test/kotlin/splice/topology/TopologyStatePathsTest.kt)
and H1a.

### The wrapper made a separate ownership decision (historical finding; replaced locally)

**Original finding.** `SupervisedStart` could recognize a redundant state selector by
[real directory identity](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/UnitOwnership.kt),
but the old wrapper treated every nonempty selector as non-default. On a *version mismatch* its stale replacement
could send an unqualified shutdown instead of using the service, and the
[receiver](../../app/src/main/kotlin/splice/app/control/mount/LifecycleMount.kt) deliberately interprets an
unqualified shutdown as service-wide. This was never a claim that an ordinary warm launch shut anything down.
Inside the wrapper, the state reader accepted a trailing comment on a daemon section header and the port reader
did not, so a launcher could combine the selected state with port 3096. The heads probe chose a port from one
environment variable or 3096, rebuilt the state directory without TOML, and could start a detached JVM.

**Now.** The wrapper's two TOML readers, port logic, stale-replacement branch and cold start are removed. It
calls `splice ensure-launch` on the installed jar (see [warm discovery](#warm-discovery-and-fallback)), which
resolves the route through the lifecycle owner: managed unit, standalone process or refusal. A stale managed
daemon is replaced only if the same PID still answers; a standalone one is stopped cooperatively only. The
refusal for a foreign owner now says to set `SPLICE_CONFIG` and an isolated `SPLICE_CONTROL_PORT`. A port
variable that repeats the unit's own port, home and state, as Claude Desktop's launcher exports, is not a
separate install. The
launcher-owner record also resolves its state from the topology. The live heads probe reads
`splice target --json` and no longer spawns a JVM. Old-shim/new-jar and updated pairs are separate
combinations; a shim already installed cannot be changed retroactively, and `shim-36` is the first that
delegates. Covered by
[RestartThroughUnitTest](../../features/lifecycle/src/test/kotlin/splice/lifecycle/restart/RestartThroughUnitTest.kt),
[ForeignUnitRestartRefusalTest](../../features/lifecycle/src/test/kotlin/splice/lifecycle/restart/ForeignUnitRestartRefusalTest.kt),
[TargetCommandTest](../../app/src/test/kotlin/splice/app/cli/TargetCommandTest.kt),
[launcher tests](../../tools/release/test/launcher.test.ts), H2a and H4a.stale.

### A rejected download could satisfy the rollback scenario (historical finding; scenario split locally)

**Original finding.** The systemd test passed the mock origin as the complete release base, so
[ReleaseUrls](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRelease.kt) asked for
`/sha256sums.txt` while the mock served the bad candidate under `/v99.9.9/`. Even if routed there, the invalid
jar cannot report a version, which is required before promotion. The test permitted manual recovery and asserted
the old build, not the failed activation, which could have been healthy throughout. This did not invalidate the
separate [simulated rollback tests](../../features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeSocketRollbackTest.kt).

**Now.** The [scenarios](../../tools/e2e/test/systemd-supervisor-e2e.test.ts) are split, each with and without
inherited listeners. **H4b.reject** asserts the checksum, jar and launcher were requested at the versioned path,
that validation refused the jar, and that no release directory or `previous` link appeared. **H4b.auto** uses a
[distinct valid release](../../tools/e2e/test/systemd-releases.ts) and a guest-only drop-in that fails only when
the candidate is the selected artifact; it records each start the manager itself attempted on the byte-identical candidate and the failure result the
manager reported (whether the start limit was reached before restoration is transient and not asserted), requires
the failed command, the log lines for restoration, and A active again with no rollback command. **H4b.manual**
lets B serve a turn first, then runs `splice upgrade --rollback` as its own action. No product flag injects the
failure. The [mock](../../tools/e2e/src/matrix/in-cell-mocks.ts) serves releases from digests staged once per
bundle rather than copying the jar per cell.

**Figure 2. Which recovery did the test exercise?** Each leaf is its own result.
A and B are distinct builds, not just strings printed by the version command.

```text
A serves a known session
  │
  ├─ Cannot fetch sums or bytes ─────► download refused; A never moved
  ├─ Bad digest or invalid archive ──► validation refused; A never moved
  │
  └─ B validates, live slot selects B
       │
       ├─ Manager attempts B and fails
       │    ├─ A serves again without user action ─► automatic recovery
       │    └─ Human repair needed ────────────────► automatic recovery FAILED
       │
       └─ B serves a turn
            └─ User selects rollback; A serves ────► manual rollback
```

The guest wrapper fails only that specific start, so this shows recovery from a **service start
failure**, not a crash in a running JVM.
[Automatic restoration](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeCommand.kt)
reports the attempted upgrade as unsuccessful even when A recovers, so the scenario asserts both the command
result and the recovered service. A nonzero exit alone cannot distinguish the first three branches.

### A session ID is not conversation history (historical finding; stand-in replaced locally)

**Original finding.** The wire client sent one prompt and appended a transcript, and the mock could return
the same text whether history existed or not, so a repeated ID and a canned reply proved reachability only.
A good test separates three user promises:

1. **Reachability:** a new request succeeds after the change.
2. **Continuity:** the client reopens the saved conversation. The upstream sees a marker from the
   first turn that the follow-up did not repeat. A fresh session given the same follow-up lacks it.
3. **No interruption:** a response already reaching the user finishes cleanly across a compatible
   handover. Reject a partial response followed by an error, premature EOF or a second terminal.

**Now.** The [wire client](../../tools/e2e/src/matrix/real-wire-claude.ts) validates and replays the saved
transcript for the session ID, reads the SSE stream by frame, and treats a second terminal, an error or
premature EOF after a visible prefix as failure. It can also signal the first visible delta to a hold marker,
which the H4a stream-hold uses. H6a asks the same follow-up in a resumed and a fresh session. This proves the
gateway carried history for this stand-in client. It does **not** prove that a particular Desktop version can
reopen its own session; the stand-in never injects the marker independently of the transcript.

## Shared mechanisms worth extracting

**Status.** The rows and bullets below keep the original evidence, which describes the code *before* these
slices. Shared owners now present in the tree, each replacing local copies rather than adding a platform module:

| Mechanism | New or changed owner |
| --- | --- |
| Test process lifetime | [`sanitizedHostEnv`](../../tools/e2e/src/daemon-env.ts) (host-convention allowlist; no listener or state selectors, including `CONTROL_PROXY_PORT`) and [private-daemon](../../tools/e2e/src/lib/private-daemon.ts) (owns the child from spawn; only that child receives requests). |
| Desktop locations | [DesktopProfiles](../../integrations/claude-code/src/main/kotlin/splice/client/desktop/DesktopProfiles.kt); finding a library does not say who owns its configuration. |
| Codex home | [UserHome.codexDir](../../core/src/main/kotlin/splice/core/config/UserHome.kt); a blank variable names no home. |
| Platform facts | [HostSystem](../../core/src/main/kotlin/splice/core/install/HostSystem.kt); artifact spellings stay with each consumer. |
| Process identity | [LinuxProcStat](../../core/src/main/kotlin/splice/core/process/LinuxProcStat.kt) parses the record; callers decide what missing evidence means. |
| Executable lookup | [ExecutablePath](../../integrations/storage/src/main/kotlin/splice/storage/process/ExecutablePath.kt); inspects files in PATH order without running them, and an empty entry never searches the working directory. |
| Service manager access | [UserManagerBus](../../integrations/storage/src/main/kotlin/splice/storage/process/UserManagerBus.kt), moved from lifecycle to `:integrations-storage`; an explicit runtime directory or session bus wins. |
| Provider work | `ProviderTurnBuild.admit` in [features/turns](../../features/turns/src/main/kotlin/splice/head/turn/ProviderTurnBuild.kt) passes the admission result into the build when the source inputs match. |
| Distribution fixtures | [`stageReleaseDigests`](../../tools/e2e/src/matrix/in-cell-mocks.ts) stages sums once per bundle. |

[Kimi token fixtures](../../integrations/providers/kimi/src/test/kotlin/splice/provider/kimi/KimiOAuthTest.kt)
exercise the login and refresh decoder, including partial rotations. [Codex code mode](../../integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/CodexCodeModeTurnBuilder.kt)
uses `ModelTierSuffix.strip` rather than keeping a second copy of the tier grammar.

### Original evidence

| Decision or resource | Original evidence and intended change | Keep separate |
| --- | --- | --- |
| Test process lifetime | [Sign-in](../../tools/e2e/src/commands/signin.ts) copies the parent environment. The fixture chooses a TOML port but inherited [port aliases](../../core/src/main/kotlin/splice/core/config/Knob.kt) can override it. [daemonEnv](../../tools/e2e/src/daemon-env.ts) removes some families but not CONTROL_PROXY_PORT. Build private daemons from [sanitizedHostEnv](../../tools/e2e/test/env-e2e-harness.ts) plus explicit fixtures. Own cleanup from spawn, not only after health returns. | Live probes and synthetic fixtures must never silently borrow each other's environment. |
| Test listeners | [Sign-in](../../tools/e2e/src/commands/signin.ts), [conformance](../../tools/e2e/src/commands/conformance.ts), [Desktop](../../tools/desktop-sandbox/lib/runtime.ts), [parity](../../tools/codemode-parity/interactive-gateway.ts) and [env harness](../../tools/e2e/test/env-e2e-harness.ts) release a port before use. Keep bound listeners for stand-ins. For an independently binding daemon use the existing private network cell where available. | A shared function that returns an unreserved number would retain the race. Portable runs are not a private network. |
| Distribution fixtures | [Environment R2](../../tools/e2e/test/env-e2e-harness.ts) and [cell R2](../../tools/e2e/src/matrix/in-cell-mocks.ts) duplicate version aliases, sums and serving. The latter reads a whole jar per cell and copies it for a response. Prepare the immutable manifest and digests once per bundle, serve files from disk; vary only the scenario's fault. | Separate request history and failure state per guest. Keep [real previous-release](../../tools/e2e/docker/upgrade-064.sh), [recut](../../tools/e2e/test/systemd-supervisor-e2e.test.ts) and synthetic layout evidence distinct. |
| Desktop locations | [DesktopAppConfig](../../integrations/claude-code/src/main/kotlin/splice/client/desktop/DesktopAppConfig.kt), [side-by-side launch](../../features/setup/src/main/kotlin/splice/setup/beside/SideBySideDesktop.kt), [copy source](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopProfileSync.kt), [MCP sync](../../features/desktop/src/main/kotlin/splice/desktop/mcp/McpDesktopSync.kt) and [discovery](../../integrations/mcp/src/main/kotlin/splice/mcp/harness/McpHarnessDiscovery.kt) reconstruct Electron roots. Share base and profile locations. | Presence of a configLibrary, eligibility for a write, symlink handling and user ownership are different policies. MCP currently limits enumeration before filtering for profiles. |
| Codex home | [Hooks](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/CodexPeerHooks.kt) and [discovery](../../integrations/mcp/src/main/kotlin/splice/mcp/harness/McpHarnessDiscovery.kt) ignore blank CODEX_HOME. [Peer attach](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCodexCommand.kt) accepts empty and makes it absolute, yielding the working directory. Share one default-home reader with injected env. | Explicit peer flags and registered [service overrides](../../integrations/mcp/src/main/kotlin/splice/mcp/harness/McpServiceClients.kt) retain their own precedence. |
| Platform facts | [Jar](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/PlatformJarName.kt), [seatd](../../features/lifecycle/src/main/kotlin/splice/lifecycle/seatd/SeatdPin.kt), [upgrade](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRelease.kt), [hub boot](../../integrations/mcp/src/main/kotlin/splice/control/mcp/hub/McpHubGate.kt) and [setup](../../features/setup/src/main/kotlin/splice/setup/capability/CapabilityLook.kt) separately interpret host facts. Share normalized OS/CPU and hub artifact eligibility. | Keep artifact spellings local. Installed, executable, manager reachable and serving are not synonyms. Do not turn a cheap PATH inspection into a process launch. |
| Process identity | [Session registry](../../features/sessions/src/main/kotlin/splice/sessions/registry/ProcPidIdentity.kt), [Antigravity](../../integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/ClaudeSessionRecord.kt) and [native Codex](../../integrations/mcp/src/main/kotlin/splice/mcp/harness/NativeCodexDaemonIdentity.kt) each index field 19 after the command in Linux proc stat. Share a parser, not a process cache. | Boot ID, PID namespace, group membership, missing data and Darwin birth evidence belong to their respective consumers. |
| Provider work | [Responses admission](../../integrations/dialects/openai-responses/src/main/kotlin/splice/dialect/responses/request/ResponsesOutputSchema.kt) and [Codex build](../../integrations/providers/codex/src/main/kotlin/splice/provider/codex/CodexProvider.kt) still walk the same tool history. Pass the admission result into building when source inputs match. [Kimi's older parser](../../integrations/providers/kimi/src/main/kotlin/splice/provider/kimi/KimiOAuth.kt) is exercised by tests while [login](../../integrations/providers/kimi/src/main/kotlin/splice/oauth/kimi/LoginKimi.kt) and refresh use the newer parser. Migrate fixtures to the used path. | Recompute for rewritten or stripped tools, never a provider-global cache. Preserve compatibility if the old parser is externally consumed. No performance claim without measurement. |

Three further places the same reuse applied (original evidence):

- **Executable lookup.** [Peer helpers](../../features/sessions/src/main/kotlin/splice/sessions/peerhost/HelperLaunch.kt)
  accept a searchable directory as an executable. [Capabilities](../../features/setup/src/main/kotlin/splice/setup/capability/CapabilityLook.kt)
  reject directories and [Mod Bun](../../features/mods/src/main/kotlin/splice/mods/install/ModBun.kt)
  requires a regular file. Share ordered PATH lookup for executable files; keep explicit overrides
  and trusted install records in the calling feature.
- **Service manager access.** [Lifecycle](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/SupervisedStart.kt)
  supplies the user bus to minimal shells. [Hub](../../integrations/mcp/src/main/kotlin/splice/control/mcp/hub/McpHubGate.kt)
  and [containment](../../integrations/mcp/src/main/kotlin/splice/control/mcp/McpContainment.kt)
  construct systemctl processes independently. Share only the bus discovery, preserving explicit guest
  buses. Verify by comparing manager reachability from Desktop and a terminal under the same user.
- **Model IDs.** [Code Mode](../../integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/CodexCodeModeTurnBuilder.kt)
  repeats the exact tier regex owned by [ModelTierSuffix.strip](../../core/src/main/kotlin/splice/core/model/ModelTierSuffix.kt).
  Use that function; leave case normalization, model eligibility and Desktop opt-in behavior local.

## Execution design

Keep the [existing five axes](../../tools/e2e/src/matrix/pict-generator.ts) for host discovery.
The branch's reported 26 generated rows cover 170 reachable pairs across 856 legal combinations.
These counts describe selection, not execution. Layout and shell are single-choice axes, so even perfect
pair coverage cannot represent a custom port **and** custom state in one TOML file, or an adopted
legacy root with a redundant selector excluded by a constraint. Pin those as named transitions.

Each journey records one result per attempt through
[`journey` and `unavailable`](../../tools/e2e/src/matrix/journey-results.ts): case ID, seed, expected outcome,
isolation, platform, worker, candidate commit, plan digest, artifact hashes, status (`passed`, `failed` or
`blocked`) and phase. Only a case with a prerequisite gap is `blocked`; the reason text is deliberately
dropped because it can carry private paths. "Not run" has no record at all, so it is detected as a missing
result against the plan, never as a skip. Do not copy credentials, URLs carrying authorization, process
environments, terminal dumps or customer data. Derive expected results from the scenario, never from the
production resolver. The existing gate carries these cases; there is no second orchestrator.

**A case's existence is not execution evidence.** Being listed in the
[plan inventory](../../tools/gate/src/ci/journeys.ts), the [ladder](../../tools/gate/config/ladder.json) or a
test file says only what the release *owes*. Evidence is a receipt for that case, from that host, for this
candidate, plan and artifact hashes, with a passing status and a complete phase.

The table keeps each case's design intent: the middle column is the scenario to build, the last is what makes
a pass mean something. Where the implementation covers a subset, the notes after the table say so.

| Case | Where and what to do | What proves the user's result |
| --- | --- | --- |
| H1a | Two disposable working directories. Explicit file, XDG and home contain different synthetic provider markers. Remove winners in order; include unset and empty selectors. Set a synthetic key through CLI, update through Console. | A new process in the other directory uses the right credential and provider. No key, lock or peer state appears in either working directory or the losing roots. |
| H2a | Private Linux guest, then a disposable Mac. Use a commented daemon header with both custom state and port. Set a conflicting legacy selector. Launch from the wrapper and CLI. | Selected listener, login and state agree; default listener and other profile are untouched. Repeat after dropping the higher-priority input. |
| H3a | On a live instance, change a global setting, override one route and edit the port. Reopen the Console, then restart with a competing environment value. | A synthetic request on each route shows the right effective value before and after restart. The port moves only on restart. A failed save is reported, not presented as persistent. |
| H4a | Private systemd user. Repeat with adopted legacy root, symlink to it, a foreign root, and an explicit endpoint collision. Trigger CLI restart and wrapper stale-version replacement separately. | For compatible handover, the old client sees a first chunk, a new generation answers another request while the first is held, then the original completes exactly once. For foreign ownership no process changes. Record full unit replacement separately from rolling handover. |
| H4b | Private systemd user, with sockets and without. Run corrupt download, valid-but-fails-at-start, and successful upgrade followed by manual rollback independently. | Distinguish never activated, failed and automatically restored, and manually restored. Record the failed attempt and restored build, listener ownership, and a successful turn on retained state. |
| H5a | Native Desktop profile, side-by-side profile, managed policy and an unrelated neighbor. Publish models, sync MCP, relaunch, undo. Include blank Codex home and explicit peer override in separate CLI cases. | Only eligible profiles change. Chosen model and tool work, the attached peer belongs to the selected home, and undo leaves non-owned files intact. |
| H6a | Real prior stable plus candidate. Seed a session and an unrelated session. Upgrade and resume the first. | A new response requires context unique to that session, absent from the follow-up prompt. A new session cannot supply it. A repeated ID with a canned reply would prove reachability only. |
| A1 / A7 | Existing five synthetic sign-in profiles. Add B while A remains, independently remove A before signing in B. Reload and restart where necessary. | Select each remaining login for a real fixture turn. Compare identity in memory; never log the token. Keep addition while occupied (A1) separate from replacement after removal (A7). |
| M1 | Exercise the example Mod with real Console authority and an app-capable client, then disable it and reconnect. | User sees the view and an action changes the next read. The disabled Mod produces no new event. HTML returned by the render route alone is a protocol result, not a rendered client. |

**What is implemented, and what is not.** The case IDs are those in the
[inventory](../../tools/gate/src/ci/journeys.ts); a per-profile or per-row suffix expands them.

- **H1a** walks explicit file → XDG → home, with both empty and unset selectors. The CLI and daemon run
  in different working directories. Each profile has its own loopback provider, and only the selected
  provider should see the CLI key and then the replacement made in the Console.
- **H2a** runs in the private Linux guest or on a disposable Mac. On Linux without the private network it is
  recorded `blocked`, never run against a shared :3096.
- **H3a** uses two providers because a shared serving override intentionally follows every command on one
  provider.
- **H4a, H4a.stale, H4a.queued** run only on Linux with a private user manager. H4a holds the first stream after
  a visible delta, restarts, lets a new client be served by the successor, then releases the original, for
  `restart`, a Dec 12 same-state shell and a symlinked state. Full unit replacement is `H4a.stale`; the queued
  turn is checked to be served once.
- **H4b** repeats for inherited and self-bound listeners (`.nonsocket`).
- **H5a** and the Codex cases run in the packaged sandbox; real system locations and managed
  policy need a disposable Mac.
- **H6a** needs the published previous stable (`SPLICE_E2E_PREVIOUS_STABLE_DIR`); without it the case is
  `blocked`, not passed. It also runs the published launcher unchanged
  against the candidate's jar and requires a refusal (no reply, no upstream turn, the candidate still serving the same
  listeners) before both session proofs. `H6a.recut` is a same-version recut and proves only that the serving fingerprint
  changed and histories stay isolated. `H6a.published-upgrade` runs in a no-network Docker upgrade against the
  published predecessor's manifest.
- **A1 and A7** exist per registered sign-in profile. **M1** needs Chromium; without it the case is `blocked`.
- **`hub`** (an HTTP request activates the installed MCP front) and **`systemd.uninstall`** run in the same
  Linux guest. `hub` first makes the service unable to start and requires the request to get no answer while the
  socket stays active, then that a request alone starts it as a new invocation. **`macos.linked-java`** and **`macos.native`** are the macOS rows.

**Figure 3. H4a, compatible rolling handover.** Read down, not by elapsed time. Use two
independent requests with enough capacity to serve both. A full unit restart is a different test.

```text
Client A                Manager / gateway               Client B
   │                           │                           │
   ├── request ───────────────►│ old generation            │
   ◄── first visible delta ────┤                           │
   │   hold upstream tail      │                           │
   │                           ├── hand over listener      │
   │                           │ successor ready           │
   │                           ◄────────────────── request ┤
   │                           ├───────────── full reply ─►│
   │   release upstream tail   │                           │
   ◄── final delta and stop ───┤ old generation exits      │
   │                           │ successor still serving   │
```

**Original finding.** The old H4a waited for the upstream hold marker, slept briefly after requesting restart
and released the first request as soon as it started the second client. The client buffered the body, so
neither a visible first delta nor a successful terminal event was established.

**Now.** The client signals the first visible delta to a hold marker; the scenario holds there, restarts, checks
the successor is a different PID on the same listeners and launcher, serves a new client from it, confirms the
original is still alive, and only then releases the tail and requires the exact reply. A partial response
followed by an error or EOF fails. The queued request is a separate scenario (`H4a.queued`) and is not required
to finish while the first turn legitimately holds the capacity. Whether the mock's hold expiry fails the
scenario first is bounded by the mock's configurable `holdTimeoutMs`.

On ordinary changes, select the cases for the affected decision and exercise precedence cheaply in
the resolver. For the release, run the host rows and required transitions on capable hosts with the
candidate. A portable redirected fixture cannot qualify native supervision or protected system locations.
Do not multiply every profile by every row. Later, generate short sequences over selected profile,
owner, login membership and active generation, retaining the minimal failing sequence.

## Preventing regressions

Remove the competing code first. Use the compiler where it can express the boundary, the existing
architecture suite where it cannot, and public behavior where separate runtimes must agree.
All four layers below exist on `main`. They are unproven for a release until the project's checks and the
release receipts say otherwise, and the gaps are listed under [limitations](#known-platform-limitations).

### 1. Make the wrong dependency unnecessary

The [module table](../../gradle/module-law.txt) already permits topology to depend on core,
not the reverse. [Lifecycle](../../gradle/module-law.txt) can use both. Keep those edges.
Moving key selection into topology would force the dependency in the wrong direction. Moving TOML
parsing or systemd into core would push infrastructure into every consumer.

- **Files:** `TopologyLoader.configPath` and `KeyStorePath.defaultPath` remain as compatibility delegates
  to `ConfigPaths.topology`; their selection branches are gone. Explicit file injection for isolated stores
  is kept.
- **Lifecycle:** the launcher passes intent to the installed JVM entry point (`ensure-launch`) without
  recursively invoking the shell wrapper. The JVM resolves and acts on one route; managed and standalone
  operations stay internal to lifecycle. No reusable “allowed to stop” flag reaches the shell.
  [The receiver's PID check](../../app/src/main/kotlin/splice/app/control/mount/LifecycleMount.kt)
  stays in force if another process takes the port between observation and stop.
- **Cross-language boundary:** only [warm discovery](#warm-discovery-and-fallback) stays in shell. The
  selected endpoint comes back as data (a port and an absolute path), not shell code.
  [Recorded launcher ownership](../../integrations/claude-code/src/main/kotlin/splice/client/wrap/WrapStateStore.kt)
  and the foreign-home native launch are preserved. A previously installed shim cannot be retroactively
  changed, so old-shim/new-jar and updated pairs are separate combinations.
- **Consumers:** the live heads probe gets the resolved target from `splice target --json`, with no
  credentials or environment dump. Isolated tests build their daemon environment from
  `sanitizedHostEnv` and own the processes they spawn. The probe's intentionally private reasoning-cache
  fixture still starts its own daemon.

### 2. Enforce the narrow boundary that is still easy to bypass

The existing [home rule](../../quality/rules/kotlin/kt-user-home-single-resolver.yml) catches direct
home lookup. The [state rule](../../quality/rules/kotlin/kt-state-paths-single-source.yml) and
[declaration check](../../tools/gate/src/lib/single-source.ts) protect root literals. Neither
says which environment reader gets to select the config file. Sharing a string constant would
still allow two opposite decisions about an empty value.

**Implemented locally:** the [ownership assertion](../../quality/architecture/src/test/kotlin/splice/quality/EnvVarsDocumentedLawTest.kt) reuses the production source inventory and environment-read extraction in
[EnvVarsDocumented](../../quality/architecture/src/test/kotlin/splice/quality/EnvVarsDocumentedLawTest.kt).
It already records literal and same-file constant reads with a location. Its documentation view
[keeps only the first per name](../../quality/architecture/src/test/kotlin/splice/quality/EnvVarsDocumentedLawTest.kt).
The ownership assertion uses the complete list **before** that reduction. The documentation view
stays unchanged. Files forwarding selectors do not acquire ownership by mentioning the variable.

| Boundary | Example that must fail | Legitimate neighboring case |
| --- | --- | --- |
| One production Kotlin owner for direct `SPLICE_CONFIG` selection | A new key helper reads the selector itself, including via a same-file constant or `.invoke`. A second site must still fail if the real owner appears first. | A command receives a chosen path. [InstallPaths](../../integrations/storage/src/main/kotlin/splice/storage/config/InstallPaths.kt) forwards selectors, and [DaemonSuccessor](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/DaemonSuccessor.kt) writes the child's selection. Neither picks a default file. |
| One path calculation for default API keys | Empty selectors write in the launch directory, or the CLI and Console use different siblings. | Explicit relative config, a filename containing spaces, and a test-owned store are allowed. Exercise H1a; do not ban the string `keys.toml` in diagnostics. |
| Only the lifecycle owner changes a managed target | A stale wrapper with a redundant selector stops the service directly, or a replacement process receives a prior stop. | Explicit service-wide shutdown remains supported. Same-home standalone daemons on independent endpoints remain usable. Exercise H4a and the ownership tests. |
| One outcome per required case and host | An omitted case, duplicate pass, skipped supervisor, wrong artifact or early rejection counted as recovery. | A scoped PR can omit cases outside its plan. A refusal counts only in an explicit refusal case. |

Give the Kotlin assertion a useful failure: offending source and line, decision owner and replacement
API. Demonstrate it with a synthetic second reader and with the real owner missing, then show a
forwarding-only fixture remains legal. Do not impose a global ban on `XDG_CONFIG_HOME`, which
also locates unrelated applications. Computed keys, other languages and a wrong implementation
*inside* the owner cannot be fully detected by this scan. H1a and H2a cover their observable effects.
If moving the read behind a module boundary removes an escape completely, prefer that to a matcher.

### 3. Prove the tests distinguish the outcomes

Use negative controls in the existing cases. A positive run is meaningful only when it could have
distinguished the closest wrong outcome. These are small fixture variations, not production switches.

| Claim | Deliberately different input | Evidence that makes a false pass impossible for that input |
| --- | --- | --- |
| Correct install | Leave a healthy second listener on the default port. | The expected listener receives the marked turn; the other listener sees no turn or stop. Compare the losing profile's files before and after. |
| Recovery | Present a valid checksum for an invalid jar, then separately fail a valid candidate's unit start. | The former never reaches the manager and cannot earn recovery credit. The latter has a failed candidate attempt followed by the old build serving without a manual command. |
| Stream completes | Return the same visible prefix followed by an error or a closed connection. | The client reports a failed or interrupted turn, not the success it reports for one normal terminal. |
| History survives | Ask the identical follow-up in a new session. | Only the resumed session's request contains the earlier marker. |
| Two accounts work | Add B to occupied A, then use A and B separately. | Two fixture identities actually serve; two visible rows backed by one token fail. |
| Hub works | Leave only the socket enabled but make the backing service unavailable. | A real client request fails. An active socket alone is not an active service; an unsupported host stays unsupported. |

For stateful coverage, start from small named sequences. Generate short variations over actions
such as set/unset, restart, add/select/remove and reopen. The independent model tracks only the
selected fixture, expected membership, visible settings and sessions. It must not call the production
resolver. Retain the seed and shortest reproducing sequence when a generated run fails; move the
minimal user-visible case into the relevant existing suite. Do not run long generated sequences
on every native host.

### 4. Make the release result auditable

The [gate ladder](../../tools/gate/config/ladder.json) assigns the journey suites to the
[packaged worker](../../tools/gate/src/ci/plan.ts). The original worker verifier knew whether the planned
workers ran against this commit but could not tell whether a combined test exercised its advertised
transitions. The plan now carries the case list, and each receipt carries results.

**Routing gap, closed in the ladder.** Scoped pre-push selection matched changed paths against task inputs, and
the matrix inputs omitted `integrations/topology/src/main/**`. The ladder inputs now include it, and the
[scope test](../../tools/gate/test/prepush-scope.test.ts) exercises the real ladder: a topology-only diff
selects `:e2eFullMatrix` and `:envE2eMatrix`, while a documentation-only diff selects neither. This was never a
claim that full CI omitted the matrix.

How the pieces fit:

1. **Plan before execution.** [`inventory`](../../tools/gate/src/ci/journeys.ts) derives the owed cases per host
   from the selected ladder tasks, never from what reported. Generated host rows expand from the existing
   generator. The `macos` worker owes its own rows; macOS owes no systemd case.
2. **Record one result per attempt.** Each case writes a line to an attempt-local file with plan digest,
   candidate commit, artifact hashes, seed, expected outcome, isolation, status and phase. Artifacts are hashed
   at the point the fixture selects the jar, and a `passed` without that selection throws. Build identity
   (`buildFingerprint` of the jar) is kept distinct from file hashes.
3. **Collect by identity.** `verifyCases` fails on a missing, duplicate, stale, misattributed, failed or
   blocked required result, on artifact hashes that differ from the receipt, and on a missing or wrong
   build fingerprint. Results ride a typed field of the worker receipt, not another file. A blocked case
   therefore fails its worker; unsupported platforms never stand in for a capable host.
4. **Bind the claim to what ships.** Release now builds the bundle first and passes the accepted
   checksums (`SPLICE_CI_STAGED`) to the gate. The plan records them, `planRead` rejects a stale bundle, and
   the packaged and macOS workers run on the staged jar for their platform
   ([`stagedJourneyJar`](../../tools/release/src/commands/accept.ts)), the launcher and installer, checked
   against the manifest. The release job also reads `sha256sums.txt` against the accepted manifest hash.
   A universal jar or an unlisted platform package is never substituted; those are reported as unsupported by
   `prepare`. Installer recovery remains distinct from managed-daemon recovery, and there is no second release
   runner.

Example of the distinction, **illustrative only**, with A the original build and B the candidate:

```text
Required: H4b.auto / Linux private user manager / failed start of B
Observed: download refused; A still serving
Result:   FAIL — no attempted start of B

Required: H4b.reject / same host / invalid archive refused
Observed: archive downloaded; validation refused; A unchanged
Result:   PASS — refusal only, not recovery
```

## Delivery order

Each row removes a competing implementation or replaces a misleading result. "Done in code" means the change is in the working tree; it is not a test result. The release-critical
work is rows 1–5. The wider cleanup can land independently unless a journey exposes a user-visible
failure in it.

| Order | Change and removal | Completion evidence | In the tree |
| --- | --- | --- | --- |
| 1. Locations | Share selection in storage, remove both local branches, extend the ownership assertion. | [KeyStoreTest](../../integrations/storage/src/test/kotlin/splice/storage/config/KeyStoreTest.kt), [TopologyStatePathsTest](../../integrations/topology/src/test/kotlin/splice/topology/TopologyStatePathsTest.kt), the architecture fixtures and H1a agree. No files migrated or silently imported. | Implemented; require the candidate's receipts. |
| 2. Target and lifecycle | Route cold, ambiguous and stale launches through lifecycle. Remove raw replacement and live-probe auto-start. Keep explicit isolated launch. | [RestartThroughUnitTest](../../features/lifecycle/src/test/kotlin/splice/lifecycle/restart/RestartThroughUnitTest.kt), [TargetCommandTest](../../app/src/test/kotlin/splice/app/cli/TargetCommandTest.kt), [launcher tests](../../tools/release/test/launcher.test.ts), H2a, H3a, H4a. Matching, symlinked, foreign and replaced owners. | Implemented; see [limitations](#known-platform-limitations) for timing scope. |
| 3. Test isolation | Private environment, owned process cleanup, streamed bundle. Remove parent environment spread and per-cell jar copies. | [signin-isolation](../../tools/e2e/test/signin-isolation.test.ts) and [matrix-wire](../../tools/e2e/test/matrix-wire.test.ts): conflicting parent port aliases, failed fixture startup; the unrelated listener survives. | Implemented; require the candidate's receipts. |
| 4. Recovery and continuity | Split the combined supervisor result; replace timed overlap and canned resume success. | H4b, H6a, the negative controls above and the independent `hub` result. The [Docker upgrade](../../tools/e2e/docker/upgrade-064.sh) is separate from same-version recuts. | Implemented; require the candidate's receipts. |
| 5. Release evidence | Report actual host rows and journey results through existing CI and staged acceptance. | [CI plan tests](../../tools/gate/test/ci-plan.test.ts) and [journey-results test](../../tools/gate/test/journey-results.test.ts) reject missing, duplicate and stale results. | Implemented; require the candidate's receipts. |
| 6. Remaining shared code | Migrate profile roots, host facts, executable and process decoding, then provider-local reuse, one consumer group at a time. | The same public fixtures still work across eligible profiles, explicit overrides and unsupported hosts. | [Shared owners and their consumers](#shared-mechanisms-worth-extracting) are in the tree. |

**Recovery during migration.** Keep existing public entry points as delegates, not two selectable
implementations. Deliver changes in reversible slices without rewriting user state. If a slice fails,
revert that slice and retain the independent reproducer. Never “recover” by scanning a working
directory for credentials, switching to another profile or disabling a required check.

**Release decision.** Require the planned cases on their stated hosts, with the expected outcome
and a usable installation after each disruption. A host that cannot run a required case leaves that
case open. A passing aggregate does not offset a lost login, a stopped neighbor or an interrupted
stream. This design reduces known failure modes; it does not establish that every possible sequence
is covered.

## Known platform limitations

- **Hosts.** Journey workers exist for Linux x64 and macOS arm64 only. The runner refuses any other host. A
  staged platform jar outside those two has no native journey worker, and the universal jar covers sign-in
  only; neither counts as evidence for another platform.
- **Linux.** H2a, H4a, H4b, H6a, `hub` and `systemd.uninstall` need bubblewrap, a private network and a user
  systemd manager with D-Bus. Without them the case is `blocked` and its worker fails; it is never skipped
  into a pass. H6a also needs the published previous stable. A recut is not a substitute.
- **macOS.** The macOS worker excludes the systemd supervisor suite. Native launcher and protected system
  policy (`macos.native`) need a disposable VM; a redirected portable run is not that evidence. Host rows that
  need a private :3096 do not run on a shared machine.
- **Desktop.** A stand-in client cannot show that a particular Desktop version reopens its own session.
- **Browser.** A1, A7 and M1 need Chromium. Rendering is checked, not appearance; a UI claim still needs
  captures.
- **Generated coverage** (26 rows, 170 reachable pairs of 856 combinations) describes selection, not
  execution, and cannot express custom state and port in one file. Those are the named transitions above.
- **Warm launch** has no dedicated release journey. A Linux loopback timing with a mock control plane and a real JVM declaration measured 717 ms median over seven launches with shim-36. It is not a production latency guarantee. Selectors, an unreadable default config, a
  different PID or a stale version all fall back to the JVM, so a cold launch pays JVM startup.
- **Not covered.** A failure during startup does not prove recovery from a crash mid-turn. Generated
  action sequences remain a proposal. A1 and A7 are the two packaged Accounts journeys, not all eight
  cases in the broader release matrix.
