# AGENTS.md — contracts for anyone (human or agent) touching splice

## The invariants (L1 retired; L2–L4 locked)

Structural walls enforce these at write time (`quality/rules/kotlin/` for the
gateway, routed at write time by
`bun tools/gate rules --stdin pretooluse`) and permanent tests enforce the behavioral
half (the Kotlin module suites, plus the migration oracle's 11 byte-exact
fixtures — `npm run oracle:replay`). Do not weaken either.

1. **L1 — hard lock RETIRED (2026-07-14); replay DEFAULT-ON (2026-10-23).** Replay is a supported, config-gated behavior (`replayReasoning`):
   earlier turns' reasoning items ride back as input until the conversation
   compacts, as Codex sends them. It shipped off from 2026-07-15 on a measurement
   that replay thinned the detailed-reasoning "wall" (~4×). The 2026-10-22
   claudex-vs-Codex comparison found the cost of off: only 26% of earlier tool
   steps reached the model with their reasoning, against about 90% in Codex,
   and a session driven by peer messages lost its reasoning at every message,
   so off is not a safe default. **Replay ships on**;
   `replay_reasoning = false` or `CLAUDEX_REPLAY_REASONING=0` turns it off.
   Current launch defaults keep `mirror_reasoning` off on every head
   (`CLAUDE.md`, "Code rules"); L2 still pins the mirror's implementation and
   wire behavior when enabled. `prompt_cache_key` (keyed on the first user
   message) warms the INPUT cache independently of replay.
2. **L2 — the mirror never regresses.** ONE `mirrorInto()`, a member of `Mirror` in
   `features/turns/src/main/kotlin/splice/head/reasoning/Mirror.kt` (wall
   `kt-l2-single-mirror-definition`; `kt-l2-mirror-delegates-to-predicate` makes it ask the one
   `willMirror` predicate instead of re-deriving the gate). It has ONE call site,
   `StreamHonesty.mirrorGated` in `.../head/pipeline/StreamHonesty.kt`, which `StreamFinish` runs for
   every turn that ends clean, so the stream turn (`SseEmitter`) and the non-stream turn
   (`CollectingTerminal`) reach the same mirror. Thresholds are named in
   `core/src/main/kotlin/splice/core/turn/ReasoningThresholds.kt`: mirror ≥20, promote ≥40. The
   empty-turn honesty check keeps no count of its own (CX-09): it asks `willMirror`, so its floor is
   the mirror's 20.
3. **L3 — honest failures.** `SseEmitter` (`features/turns/src/main/kotlin/splice/head/wire/SseEmitter.kt`)
   is the sole owner of how a turn ends: the only code that can write `message_stop` or
   `message_delta`, and the only file that may hold the `end_turn` literal (walls
   `kt-l3-sole-wire-terminals`, `kt-l3-end-turn-literal`). A clean stop is reachable only via
   `emitTerminal(...)` (which owns stop_reason derivation), a failure only via `emitError(...)` (an SSE
   error event, so Claude Code retries), and a client that is gone seals via `abandon()` with nothing on
   the wire. The non-stream `CollectingTerminal` builds its one JSON body from
   `SseEmitter.TerminalEnvelope`, so it holds no stop_reason of its own. A failed or truncated stream can
   never masquerade as a clean `end_turn`.
4. **L4 — no fake summaries.** Empty in, empty out. Promote-to-text promotes
   MODEL content (the reasoning summary) only; the only fabricated literals
   anywhere are error strings and `[… omitted …]` markers.

## External contracts (must not change)

- State FILENAMES are byte-identical: `<state>/codex-usage.json`,
  `<state>/codex-ratelimit.json`, `<root>/claudex-compact-stats.jsonl`. The state ROOT is not a
  frozen contract any more — V4-177 moved it to `~/.splice/state` and adopts a pre-0.4
  `~/.claude-codex/state` in place when that is the only one on the box. Resolve it through
  `StatePaths`, never by spelling either root (ast-grep wall: kt-state-paths-single-source).
- Head CONFIG dirs keep their names, and are a different contract from the state root even where
  they collide: `~/.claude-<headKey>` — `~/.claude-codex`, `~/.claude-splice`.
- Ports: claudex 3099, control 3096. `/health` keeps `version`.
- Discovery prefix `claude-codex--`; the pinned model is excluded from
  `/v1/models` (it rides `ANTHROPIC_CUSTOM_MODEL_OPTION`).
- Effort precedence (v27): explicit body effort field, then the Claude
  `/effort` picker (`thinking.budget_tokens`), then config/env fallback, then
  `high`. Compact turns inherit the session's own model AND effort (a mismatch on
  either invalidates the prompt cache and re-reads the whole transcript cold), and
  are built EXACTLY like a turn — same tools, same code-mode declaration and
  guidance (2026-09-21: dropping `splice_exec` on compaction cost the whole
  transcript's cache on every compaction, `cached_tokens=0`).
- Mirror wire format: `\n[reasoning summary]\n<text>\n` (`mirrorWireText`).
- Legacy reasoning replay envelope (`ReasoningReplay` in
  `core/src/main/kotlin/splice/core/reasoning/Replay.kt`): accept
  `redacted_thinking` blocks tagged `splice-reasoning` v1; encode/decode stay
  paired (a tag/version bump strands in-flight transcripts). New Responses
  turns retain encrypted reasoning in ordered server-owned history and emit
  only readable reasoning, so replay does not create empty client Thinking rows.
- `prompt_cache_key`: `splice-<sha256(first user message)[:32]>`, stable per
  conversation. Changing the derivation cold-starts every live session's cache.

## Management API

> **Wire contract, Kotlin implementation.** The behaviour below is the contract; the `server/`
> Node tree that first implemented it was **deleted on 2026-08-10** (P8-CUT). The live sources are
> `app/.../control/ControlServer.kt`, `features/turns/.../wire/SseEmitter.kt` and
> `features/turns/.../reasoning/Mirror.kt`. Where this section still reads as prose about a
> `.mjs` file, treat the contract as authoritative and the filename as history — the 11 byte-exact
> oracle fixtures pin the wire itself.

There is NO `/mgmt` API any more. The Node proxies served `GET /mgmt/status`, `/mgmt/config` (and
`PATCH`), `/mgmt/usage`, `/mgmt/compact`, `/mgmt/auth` (and `POST /mgmt/auth/refresh`), `/mgmt/logs` and
`/mgmt/models` on every head; the Kotlin daemon registers none of them, so nothing answers them, and a tool or
doctor check built on one fails. What they showed is the control plane's `/api/*` (next section), which reads the
one JVM's state in process: `/api/status` and `/api/heads`, `/api/config`, `/api/usage`, `/api/compact`,
`/api/auth` and `POST /api/auth/{head}/refresh`, `/api/logs` and `/api/logs/{head}?tail=N`, `/api/models`.

A head is a loopback listener per `[heads.<key>]` and serves five routes (`features/turns/.../head/HeadEngine.kt`,
`routes`; the doors are `Door` in `ClientAuth.kt`):

| route | who may call | purpose |
|---|---|---|
| GET /health | anyone (open probe) | version and the head's state |
| GET /v1/models | a caller who may run inference here | the head's model list |
| GET /wire | the management key alone | the operator's view of what the head sent upstream; 404 naming the knob while capture is off |
| POST /v1/messages | a caller, plus a credential to forward on a head that only forwards | a turn |
| POST /v1/messages/count_tokens | a caller | a local token estimate |

Config layering, lowest to highest (`core/.../config/ConfigService.kt`, `snapshot`): defaults ←
`[defaults]` and `[daemon]` TOML ← state/config.json ← env (each knob's own names) ← runtime PATCH ←
`[providers.<key>.overrides]` TOML (inherited by commands on that provider for shared/trace/display knobs,
and direct for the gateway's `providers.<key>` layer) ← `[heads.<key>.overrides]` TOML, which
`getConfig(headKey)` folds in for that head. The per-route layer is the
MOST specific and beats every shared layer, a runtime PATCH included: a console PATCH answers `applied` and moves
the global `effective` view while a route whose overrides set the same key keeps its own value. A knob only the
daemon-wide value reaches ignores a per-route value, and a global PATCH rejects a route-only knob. A PATCH beats
every shared layer until restart, persists best-effort to state/config.json (the answer says `persisted`, or
`not_persisted` with why), and that copy sits below env at the next boot. `PATCH /api/config?head=<key>` writes
shared serving overrides into `[providers.<provider>.overrides]` and command-local overrides into
`[heads.<key>.overrides]` in `splice.toml` (`HeadOverrideLanding`).

Which keys need a restart is NOT a hand list here — a hand list is wrong the day a knob is added,
and this one had been wrong for a long time (V4-109: it named four, while nearly every knob is
snapshotted at `Daemon.start` and only the hot few apply live). Ask the machine instead:
`restartRequiredKnobKeys` in `core/.../config/KnobKind.kt`, derived from the `Knob` enum's
own flag. On the wire each knob in `GET /api/config`'s `knobs` carries `disposition` (`restart` or
`live`), and a PATCH answers `restart_required` with the applied keys that wait for a restart.
Everything else hot-applies on the next request.

All routes share ONE `ConfigService` (one JVM — unlike the Node lineage's
process-per-head), so a knob read via `getConfig()` governs EVERY route. Serving bounds
that belong to a single upstream account — `upstreamTimeoutMs`, `firstByteTimeoutMs`, `streamIdleMs`,
`stallReanchorMs` — are `KnobScope.PROVIDER_BOUND` (`[providers.<key>.overrides]` only; refused on
`[heads.<key>.overrides]`). Shared knobs such as `maxInflight` and `maxQueued` live under
`[providers.<key>.overrides]` (and may be overridden per head), while route-only settings such as
`trace` and `wireTap` live on `[providers.<key>.overrides]` or `[heads.<key>.overrides]` (see `Knob.kt`
and `KnobKind.kt`). NB `ConfigService(headOverrides = …)` is NOT per-head: it
is the flat GLOBAL layer sourced from the topology file. The per-route maps are
`perHeadOverrides` and `inheritedOverrides`.

Standing system prompts are NOT knobs; they are three topology LAYERS, applied in this order:
head (`[heads.<key>]` system_prompt / system_prompt_file / system_prompt_mode), project
(`[projects."<root>"]`, same keys, a relative file resolves against the root) and project-head
(`[projects."<root>".heads.<key>]`). The project is the deepest configured root containing the
session's cwd (`SessionProject`). Appends stack as trailing blocks; a replace drops the client's
field and every earlier layer. No projects table = V4-36's bytes. Resolver:
`core/.../prompt/SystemPromptLayers.kt`; applied in `TurnPrompts.applySystemPrompt`.

## How splice is used: `claude` on the door (door-default, Nov 17, 2026)

splice is used through its **door** (docs/specs/door-default.md): the terminal's plain `claude`, launched through
splice, talks to `/door` on the control port with a terminal key of its own (`TerminalCaller`), and Claude Desktop's
Code tab talks to the same door with Desktop's key (`DesktopCaller`); `/desktop`, the path before 0.6.4, still answers.
Each caller starts on a model of its own: the terminal's `claude` on the lane's (`ClaudeLane.starting`), Claude Desktop
on the one `splice desktop on --model` names, which its picker lists first (`DesktopSwitch`). The model a turn names
picks the provider
(`DoorRouting`); `/model` lists the gateway's models (`GET /door/v1/models`). A launch on the door starts Claude
Code in its gateway mode (`ANTHROPIC_BASE_URL` at the Splice gateway, the terminal key as `ANTHROPIC_AUTH_TOKEN`,
`CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1`, no `CLAUDE_CODE_USE_*` switch), sets `ANTHROPIC_MODEL` and
`DISABLE_LOGIN_COMMAND`/`DISABLE_LOGOUT_COMMAND`, sets the client's timers, windows and `NO_PROXY` as a head's launch
does (`LaunchClientTimers`, `LaunchModelEnvironment`, `LaunchAmbient`), lays a `--settings` overlay carrying the hook
that answers `/login`, no model list, and in its `env` every non-secret value of the launch with each provider switch
`0` and every other credential, tier and model option empty (so a settings file cannot outrank them; the key never
goes in it), and sets no `CLAUDE_CONFIG_DIR`. The one file it lays in `~/.claude` is its bare `/login`,
`commands/login.md` (`DoorLogin`), which opens the accounts page
through `splice console`: laid where it is missing, never over a `/login` the person wrote, and taken out by
`splice uninstall`.

- **Custom heads are deprecated and will be removed in a coming release** (head-catalog, Nov 19, 2026). A custom head
  is a head's own command (`claudex`, `claude-grok`, `claude` on its head, every command `splice add` links) and its
  own Claude folder; `claude` through the Splice gateway, with `/model <selector>`, replaces them, and every model name
  of today keeps working. In this release they still launch: every head's command starts Claude Code through the Splice
  gateway in gateway mode, as `claude` does, but a head that forwards the person's own Claude login. Each head launch's
  warning carries one line built by `HeadsDeprecated` (`features/launch/.../recipe/ClaudeDoor.kt`): the coming
  removal and what to type; `claude` on the gateway carries none. `splice claude retire <command|key>... | --all`
  moves a head's command link and splice's settings in its folder into a dated backup, `splice claude restore` puts
  them back byte for byte, and `splice claude check [--json]` says whether one way and one list hold. Retiring is the
  person's act: an upgrade retires nothing.
- **One list.** Every session's `/model` is the Splice gateway's `/v1/models` answer (`GatewayModels`, from
  `DoorCatalog.picker`), which Claude Code discovers in gateway mode. No launch carries a model list of splice's:
  no `modelPicker`, `availableModels`, `enforceAvailableModels`, `modelOverrides`, `additionalModelOptionsCache` or
  tier variables, in the `--settings` overlay, the environment, or any Claude folder splice writes. A door launch's
  overlay names the tier variables empty, which clears a list a settings file lays and lays none.
- **The lane** is in `claude-lane.json` in the state folder (`ClaudeLaneRecords`): the one chosen with `splice claude
  door`, or with none chosen, the door, except that an old `splice.toml` with a head whose command is `claude` (or a
  `[remote.claude]`) keeps `claude` on it until `door` is chosen. `splice setup` links `claude` on the door and adds no head keyed
  `claude`.
- **Isolation holds.** The terminal key and Desktop's key are separate files; `splice desktop off` and
  `rotate-key` never touch the terminal's.

## Control plane (spliced)

> **Wire contract, Kotlin implementation.** Same caveat as above: the control plane is now
> `app/src/main/kotlin/splice/app/control/ControlServer.kt`. The Node
> `src/control-server.mjs` it replaced was deleted on 2026-08-10.

The control plane is centralized. `spliced` (`ControlServer.kt`, loopback
`:3096`, `controlPort`) hosts a bearer-guarded `/api/*` that AGGREGATES every head
(same mgmt-key). The console returned on Oct 10, 2026 and is served only by this
central control plane through `ConsoleMount`; heads have no `/dashboard`.
Console assets use the same authenticated `/api/*` surface. Every head runs inside the
daemon's one JVM, so the control plane reads head state, config and file-based truth
(auth, usage, compact) in process, and a DOWN head is still visible. The table lists the
routes the old aggregate served; the full set is whatever the mounts under
`app/src/main/kotlin/splice/app/control/mount/` register.

| route | purpose |
|---|---|
| GET /api/heads · POST /api/heads/:head/{start,stop,restart} | live status + full lifecycle |
| GET \| PATCH /api/config | effective + layers; PATCH goes to the one `ConfigService` (`?head=<key>` writes that head's overrides) |
| GET /api/usage | per-head 5h usage + soft-warn (ok/warn/critical) |
| GET /api/auth · POST /api/auth/:head/{refresh,login} | per-head auth; codex browser login |
| GET /api/compact · GET /api/logs/:head | compact stats, per-head log tail |

- **Head lifecycle is shared** (`HeadLifecycle`, `features/turns/src/main/kotlin/splice/head/lifecycle/`):
  every head runs inside the daemon's one JVM, so start, drain, stop and restart exist once per head,
  serialized under one mutex, behind the `Head` contract in `core/.../head/Head.kt`. The console's
  `POST /api/heads/:head/{start,stop,restart}` (`FleetMount` → `HeadOperations`, `features/heads`) and
  the daemon's own drain-and-stop reach that same object, never a forked copy. The CLI launcher holds no
  head code: `app/src/main/dist/bin/splice-launch` cold-starts the daemon if it is down and POSTs
  `/launch`, and `LaunchService` (`features/launch/.../recipe/`) returns the exec recipe. No head is
  spawned as a child process, so there is no inherited environment to strip: a head reads config
  through the one `ConfigService`, where env sits below a runtime PATCH (see "Config layering").
- **Config PATCH needs no fan-out**: heads share the one `ConfigService`, so the PATCH
  lands in its runtime layer once and persists to state/config.json. A head whose
  `[heads.<key>.overrides]` sets the key keeps its own value (see "Config layering").
- **Soft-warn never blocks** (`core/.../usage/UsageWarn.kt`, `usageWarnPct` / `usageWarnTokens5h`):
  drives the statusline `⚠`.
- Heads serve no `/mgmt` and no `/dashboard`; a launch cold-starts the daemon when it is
  down (`splice-launch`).

## Gates

```
npm run gate          # all Kotlin/Node/release/OSS checks, ONE PASS/FAIL
npm run gate:rules    # ast-grep scan (tree) + rule red/green tests
npm run test:hooks    # orchestrator routing tests
```

The Kotlin gateway tier runs under `./gradlew check` (from the repository root, JDK 21): module-law
(config-time), detekt (`maxIssues:0`), the Konsist architecture laws (:quality-architecture), every unit test, and the
1000-stream load test. It runs in CI (`gateway-gradle` job) and inside `npm run gate`. Before this
existed it was authored but NEVER executed by automation — only the ast-grep walls ran.

`:quality-architecture` covers the real invariants (L2/L3, wire and security, cancellation,
compaction, module/layer DAG, auto-close, documented operator surfaces) plus the constructor
subsystem-width ratchet for domain classes. Composition roots and wiring/mount roots (`Daemon`,
`ControlPlane`, `ControlServer`, `LaunchService`, `HeadServerFactory`, `*Wiring`, `*Mount(s)`,
`*Assembly`) are exempt from that width because wiring many collaborators is their job. File and
package concentration is not gated: `ConcentrationLawTest` was retired on 2026-12-19 because its
file-count cap sharded healthy packages and its median-ratio metric penalised normal splits.
Detekt's structural ceilings are idiomatic (`TooManyFunctions` 25, `LongMethod` 80, `LargeClass`
600, `ReturnCount` 5); `LongParameterList` ignores defaulted parameters and skips `@Serializable`
outside-format records.

Green means all of them. A wall block means fix the code, not the wall — never trust a filtered
`gradle | grep` exit; read the real `BUILD SUCCESSFUL` / `GATE: PASS`.

## PR titles are linted; branch commits are not

The org-injected PR-title gate enforces Conventional Commits on the **PR title** via a REQUIRED
check. This repo used to ship `.github/workflows/pr-title.yml`; that workflow is deleted. The
allowed types live once, in `tools/gate/src/lib/conventional.ts`.

    bun tools/gate title "feat(scope): subject"

Scope optional (`fix(walls): ...`). Anything else fails the org check and blocks the merge.

WHY THIS IS EASY TO GET WRONG THREE TIMES IN A ROW (it happened, 2026-07-28/29): branch commit
messages are NOT linted, so `harden(walls):` and `verify(x):` write and review fine locally, and the
title is checked only after the PR exists — late, well after the work reads finished.

AND THE CHECK IS NOT SUFFICIENT. Corrected 2026-07-29, same day the original claim was written: this
section used to say the PR title "replaces your branch commits in main". It does not always. PR #66
passed `lint` with the title `chore(reasoning-cache): ...` and landed on `main` as
`verify(reasoning-cache): ...` — its BRANCH COMMIT subject, a type the linter forbids. So a green
`lint` does not guarantee `main`'s history complies; the squash subject can come from either source
and which one is not reliably predictable from the PR (#66 had 3 commits and used the commit message,
#65 had 1 and used the title, so it is not a commit-count rule — mechanism undetermined).

PRACTICAL RULE, and it costs nothing: make the BRANCH COMMIT SUBJECT use an allowed type too. Then
whichever source the squash picks, `main` is compliant. Do not rely on the title check alone.

Pick the type by running that script BEFORE opening the PR. `gh pr create --body ...` bypasses
`.github/PULL_REQUEST_TEMPLATE.md`, so the template's reminder never reaches an agent — this section
is the one that does.

## Enforcement tiers (#924: make drift not compile)

Each failure class this codebase hit is now stopped by the STRONGEST tier that can express it —
CLAUDE.md/review are the last resort, not the first. Measure the generator (agents keep writing
this), not the clean snapshot.

| failure class | tier that now stops it |
|---|---|
| illegal module dependency | T1 config-time `check{}` (`splice.module-law.gradle.kts`) — build error |
| `stream_options` / request-body gzip (vendor 400s) | T2 ast-grep walls, now **default-deny** across all modules (`kt-no-stream-options-request`, `kt-no-request-body-gzip`) + T2 transport-shape test (`UpstreamClientTransportTest` pins body == `UTF-8(json)`, no `Content-Encoding` — the CLASS, not just the `GZIPOutputStream` name) |
| non-atomic 0600 credential write (kimi world-readable window) | T1 single primitive `core/util/SecureFile.writeAtomic0600` — the only writer |
| duplicated percent-encoder / form body | T1 single `core/util/FormEncoding` |
| JSON null read as the literal `"null"` (null auth token → live-looking bearer `"null"`) | T1 `core/util/JsonScalars.str`/`str(key)` (JsonNull-filtering) + T2 wall `kt-json-scalars-single-source` (provider-scoped: a new provider re-deriving `?.jsonPrimitive?.content` fails the build) |
| duplicated JSONL append + tail reader (perf/compact drift; `:perf` reached into `:compact`) | T1 `core/util/JsonlSink.appendLine`/`readTail` + wall `kt-jsonl-sink-single-source` |
| `runCatching` swallowing cancellation → leaked turn (600% CPU) | T2 wall `kt-no-runcatching-in-coroutine` on the turn/stream path |
| god class suppressed instead of split | T2 detekt `ForbiddenSuppress` + wall `kt-no-quality-suppress` |
| config weakened to hide findings | T2 `bun tools/gate rules` config guard (no baseline, maxIssues:0, walls stay `severity:error`) |
| the tiers never running | T0 `gateway-gradle` CI job + `bun tools/gate run` — everything above actually executes |

The gate reads **real** exit codes (`bun tools/gate run` → `GATE: PASS/FAIL`); a filtered `gradle|grep`
exit masked BUILD FAILED twice — never trust one.

## Compaction doctrine

Detection is a POSITIVE marker only: the verbatim v2.1.207 summarizer prompt
("tasked with summarizing conversations"), tools-agnostic — real compaction
requests carry tools, and the builder keeps them: a compaction's upstream bytes
must match the preceding turn's prefix (cache law). Never add size/content
heuristics (the v13/v24 misfire class). The shadow classifier logs
`{has_marker, tool_count, sys_len}` on every request; the marker canary test
pins the sentence. On drift: update `compactMarkers` + fixture together.

A context overflow ends with a non-retryable 400 before streaming, or an error event when a stream
has already begun. On a later prompt, `prompt is too long` tells Claude Code to compact. On an
oversized compaction, the same words followed by `N tokens > M` tell it to drop oldest rounds and
retry the summary, not resend the same request. Use unscaled input tokens and a retry target that
leaves room for the summary. A first exchange has nothing to drop and keeps its own wording.
Splice does not shorten the transcript or retry the refusal itself.

## Out of scope (locked)

No transcript shrinking. No fake summaries (L4). (Reasoning replay was formerly
out of scope; as of 2026-07-14 it is supported, and since 2026-10-23 it is
default-on — see "L1" above.)

