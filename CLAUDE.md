# CLAUDE.md — working on splice with Claude Code

Read `AGENTS.md` first: it holds the invariants, the external contracts and the gates. This file adds
the working rules for a Claude Code session contributing to splice. `.github/CONTRIBUTING.md` covers
prerequisites, the gate commands, PR titles and releasing.

## Working

- The gate and Gradle builds are slow. Run them in the background and keep working on the next
  thing; come back when the result arrives.
- Edits are checked as you write them: `.claude/settings.json` runs `bun tools/gate rules` and the
  no-Python guard on every Write and Edit. A wall that blocks an edit means the code is wrong, not
  the wall.
- The pre-push hook runs the gate on what you push. That run is the check; there is no need for a
  separate duplicate run before pushing.
- Work goes on a short-lived branch off `main` and reaches `main` through a pull request. Versions
  and releases are cut by the maintainers.

## Claude Desktop gateway models and reasoning

Desktop's picker must follow the available providers' model catalog, including their names,
descriptions and reasoning options. `CatalogBuild` builds that catalog from provider listings (never
hardcoding cloud provider models). The door and Desktop paths share `DoorModelWire`, so preserve the
provider's other properties and keep model IDs consistent between discovery and Desktop's
configuration. `GET /door/v1/models` and `/desktop/v1/models` serve the same catalog; Desktop
receives the descriptions through discovery.

Every model has reasoning levels in the catalog, with nothing for the person to set: the provider's
own, else its declared `chat_effort_vocabulary`, else `low`, `medium` and `high` starting at `high`.
Never leave a model without them because its provider's list names none or says it does not reason.
The one exception is a provider the person set `quirks.reasoning_effort = false` for, whose requests
carry no effort. Claude's own models keep what their list names: Desktop holds their levels itself.

For a model with named reasoning levels whose provider did not supply `thinking`, the gateway
builds it in this shape using the provider's actual levels and default when known. Preserve an
existing provider-supplied `thinking` value:

```json
{
  "thinking": {
    "type": "effort",
    "effort_options": [
      { "id": "low", "name": "Low" },
      { "id": "medium", "name": "Medium", "recommended": true },
      { "id": "high", "name": "High" }
    ]
  }
}
```

The installed Desktop 6.28899.2 does not use discovery's `thinking` to build its reasoning
selector. It first takes its picker from the applied 3P configuration's `inferenceModels`, then
joins discovery rows by ID for descriptions and names without a `labelOverride`. Keep
`modelDiscoveryEnabled` on and generate `inferenceModels` from the same catalog:
`DesktopModelSettings` uses `behavesAs` with the
newest served Claude Opus and `maxEffort` to enable the control for other providers. Without a
served Opus, that projection falls back to the built-in `claude-opus-4-8` and still provides their
control. `DaemonDesktop` republishes the list
at startup and when credentials or provider rosters change; Desktop reads the configuration at
launch, so quit the whole app and reopen it when verifying a change.

Desktop's `maxEffort` caps its own low/medium/high/xhigh/max sequence; it cannot express gaps,
`minimal`, or `ultra`. The gateway still publishes the provider's exact options, but a visible
selector alone does not prove that Desktop shows precisely those options. See
`docs/specs/desktop-full.md` and `DoorPickerRowsTest` for the integration and its checks.

## Code rules

- **Retries are total.** Known errors get a specific plan; every other error gets a bounded
  generic retry and an honest message.
- **Idle is a probe, never an error.** Act only on a dead path, by re-anchoring. Never reap a model
  that is thinking in silence.
- **Vendor facts stay in their provider module.** A shared file carries at most one dispatch line
  per head.
- **Heads are isolated.** No head's state leaks into `~/.claude` or into another head. Resuming a
  session on another head is an explicit `-r` copy with its model rewritten.
- **Reasoning effort is part of the prompt-cache key.** Never vary it by turn type, compaction
  included.
- **Boot fails closed.** Config findings refuse boot, all listed at once, and the CLI offers an
  interactive fix session. Never boot past a finding and never fix one silently.
- **Adding a head is one of three moves:** reuse a schema (pure TOML), declare a new one (dialect
  and auth grammar), or reuse one and reshape it (quirks).
- **`mirror_reasoning` stays false on every head.** Don't re-enable it for parity or continuity.
- **The Responses websocket transport ships off.** Turning it on is a one-line TOML change by the
  user, never a code default.
- A cross-head fallback for a primary head that is hard down is a product decision. Propose it in
  an issue rather than building it into a change.
- **No Python.** Repo tooling is Bun/TypeScript, and the gate fails on a tracked `.py` file.

## Kotlin style

- No new top-level functions and no new companion objects. Top-level `const val` is allowed. Test
  sources are exempt. The `quality/rules` walls enforce this.
- The architecture rules pack (`quality/rules/kotlin`) is wanted: when a rule contradicts the
  architecture, the architecture is what changes.
- No detekt or ast-grep suppressions. The exceptions are structural config, not suppressions:
  `LongParameterList` ignores defaulted parameters (optional seams) and skips `@Serializable`
  classes, which mirror an outside format (`splice.toml`, saved state, wire bodies) field by field.
- Detekt's structural ceilings are idiomatic (`TooManyFunctions` 25, `LongMethod` 80, `LargeClass`
  600, `ReturnCount` 5). The coupling invariant is architectural: a domain primary constructor
  spans at most 6 `splice.*` subsystems, while composition roots and wiring/mount roots
  (`Daemon`, `ControlPlane`, `ControlServer`, `LaunchService`, `HeadServerFactory`, `*Wiring`,
  `*Mount(s)`, `*Assembly`) are exempt. File/package concentration is not gated; that metric was
  retired because it rewarded sharding packages and punished healthy splits.

## Tests

- A test checks what a user sees or what a route returns. No test asserts how the code works
  inside: no call counts, no "method X was called", no file-read counts.
- A fix doesn't need a new test unless that test checks user-visible behavior. Speed claims are
  shown by timing a real run, not by a test.
- When a change deliberately alters behavior, the tests that pinned the old behavior are deleted
  or rewritten in the same change, and the commit says so. Never restore old behavior to make an
  old test pass.

## UI changes (the console)

A claim about how something looks is shown by a capture or by measuring the rendered DOM, never by
a passing test, an HTTP 200, a grep, or a name's absence from the source. Before calling a console
change done:

1. Open every page you changed on the build you are describing, in dark and light themes, at a
   standard width (1440 px) and a wide desktop width (around 3400–3800 px), and look at every
   screenshot.
2. Fix what is broken: text over text, clipped text, content past the edge, crowding, walls of
   explanation, and any control whose effect a first-time user couldn't tell from the screen.
3. Judge use, not only defects: check what each control shows and does, that actions line up
   across cards and rows, and that the page matches its neighbours.
4. Attach the screenshots you judged to the pull request.

A number that could mislead is fixed in the number or its label. A short line beside a control is
fine when its name alone would be cryptic.
