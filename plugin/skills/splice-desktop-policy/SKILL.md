---
name: splice-desktop-policy
description: Configure, inspect, override, and troubleshoot Claude Desktop third-party (3P) managed policy, model picker behavior, Code-tab context windows, and managed `processWrapper` on Splice. Use whenever changing Claude Desktop policy settings (`Settings -> Desktop policy`, `GET/PATCH /api/desktop/policy`, `~/.splice/state/desktop-policy-overrides.json`), checking why a Desktop feature/marketplace/effort/permission mode is enabled or blocked, debugging `code_window`/`code_window_1m`, `behavesAs`/`maxEffort`, or fixing `[custom-3p] configuration warning` / `parentSettingsBehavior`.
---
<!-- splice-managed: splice-plugin -->

# Claude Desktop 3P Managed Policy on Splice

When Claude Desktop runs on Splice (`splice desktop on` or `splice launch claude-desktop`), Splice configures Desktop in third-party (3P) gateway mode pointing `inferenceGatewayBaseUrl` at `http://127.0.0.1:<control_port>/door` (default `3096`) and supplies a complete flat policy object.

Complete catalog of all 5 groups, 28 editable keys, 15 locked keys, and validation rules: [references/policy-catalog.md](references/policy-catalog.md).
Exact shipped defaults JSON: [references/ccd-policy.json](references/ccd-policy.json).

---

## 1. Mandatory Reload Rule (READ FIRST)

> **Claude Desktop reads its applied 3P configuration and `claude_desktop_config.json` ONLY at launch.**
>
> After **any** policy edit (`Settings -> Desktop policy` or `PATCH /api/desktop/policy`), sign-in, added provider, `code_window` change, or MCP mode toggle, you MUST **fully quit Claude Desktop and reopen it** (closing the window is not enough).
>
> Check `restart_required` in `GET /api/desktop/policy` or run `splice desktop` to see whether Desktop has loaded the latest published configuration.

---

## 2. Policy Layering (Lowest to Highest)

Splice builds Desktop's effective policy in five layers (`DesktopPolicyLayers` + `DesktopPolicy`):

1. **Built-in floor (`DesktopPolicy.given()`):** `projectsEnabled: true`, `autoModeEnabled: true`.
2. **Shipped defaults (`ccd-policy.json`):** Bundled in [references/ccd-policy.json](references/ccd-policy.json) — enables Chat, Cowork, Code tab, built-in browser (`allow`), projects, scheduled tasks, skill creation, extensions, local MCP servers, 30-minute MCP timeout (`1800`s), `coworkEgressAllowedHosts: ["*"]`, tool search, `modelPrefer1mContext: true`, `defaultModelEffort: "high"`, and `claudeAiImport`.
3. **Claude Code preference carry-over (read-only):** Splice reads `~/.claude/settings.json`, `~/.claude/settings.local.json` (local wins over base), and `~/.claude/plugins/known_marketplaces.json` without modifying them:
   - `effortLevel` -> `defaultModelEffort` (if in `low`, `medium`, `high`, `xhigh`, `max`; `auto` is skipped)
   - `permissions.defaultMode` -> `codeDefaultPermissionMode` (`"default"` maps to `"manual"`; also accepts `acceptEdits`, `plan`, `auto`, `dontAsk`, `bypassPermissions`)
   - `promptSuggestionEnabled` -> `promptSuggestionEnabled`
   - Reachable GitHub, git, and HTTP(S) marketplaces from `known_marketplaces.json` and `extraKnownMarketplaces` are merged (deduplicated by `source` + address) into `allowedPluginMarketplaces`. Local folders, sparse checkouts (`sparsePaths`), and credentialed URLs are intentionally omitted.
   - **Not copied into managed policy:** Claude Code MCP servers, permission rules, status lines, and claude.ai logins. (MCP servers and skills sync separately into Desktop's local profile.)
4. **User overrides (`~/.splice/state/desktop-policy-overrides.json`):** Edited via **Console -> Settings -> Desktop policy** or `PATCH /api/desktop/policy`. Wins over layers 1-3 and is pushed immediately to every Desktop 3P configuration on the door (including side-by-side profiles). Partial `claudeAiImport` overrides merge over the base `claudeAiImport` object.
5. **Locked Splice-owned keys (15 keys):** Gateway URL, credential helper, `inferenceModels`, `deploymentMode: "3p"`, `disableDeploymentModeChooser: true`, `modelDiscoveryEnabled: true`, `inferenceGatewayAutoModeServerChecks: false`, `inferenceModelPricingEnabled: false`, `inferenceStreamIdleTimeoutSec: 900`, `claudeCodeProcessWrapperEnabled: true`, `deploymentDisplayName: "Splice"`, and custom headers (`X-Splice-Caller: desktop`). **Never editable via overrides.**

---

## 3. Reading & Changing Policy Overrides

Use **Console -> Settings -> Desktop policy** (`splice console`, then `goto settings`) or the loopback control API with the management key (`~/.splice/state/mgmt-key`, never printed):

```bash
# Inspect all 5 groups, defaults, effective values, overrides, locked keys, and restart_required
curl -fsS -H "Authorization: Bearer $(cat "${SPLICE_STATE_DIR:-$HOME/.splice/state}/mgmt-key")" \
  http://127.0.0.1:3096/api/desktop/policy

# Set one or more editable keys
curl -fsS -X PATCH \
  -H "Authorization: Bearer $(cat "${SPLICE_STATE_DIR:-$HOME/.splice/state}/mgmt-key")" \
  -H "Content-Type: application/json" \
  -d '{"defaultModelEffort":"xhigh","mcpToolTimeoutSec":2400}' \
  http://127.0.0.1:3096/api/desktop/policy

# Reset a key back to its underlying default (layer 1-3) by passing null
curl -fsS -X PATCH \
  -H "Authorization: Bearer $(cat "${SPLICE_STATE_DIR:-$HOME/.splice/state}/mgmt-key")" \
  -H "Content-Type: application/json" \
  -d '{"defaultModelEffort":null}' \
  http://127.0.0.1:3096/api/desktop/policy
```

- **Fail-closed validation:** `PATCH /api/desktop/policy` validates every key before writing. Any locked key, unknown key, wrong JSON type, out-of-range integer, or credentialed marketplace URL rejects the entire body with `400` and `{ "error": "...", "keys": { ... } }`.
- **Unreadable overrides file:** If `desktop-policy-overrides.json` is malformed JSON on disk, `GET` reports `overrides_error` and `PATCH` returns `409 Conflict` until the file is fixed or moved aside.
- **Unrecognized entries on disk:** Unknown or invalid keys hand-edited into `desktop-policy-overrides.json` are listed in `ignored` and never given to Desktop.
- **Where Desktop's applied config lives:**
  - Linux: `~/.config/Claude-3p/configLibrary/<id>.json` (or `$XDG_CONFIG_HOME/Claude-3p/configLibrary/`)
  - macOS: `~/Library/Application Support/Claude-3p/configLibrary/<id>.json`
  - If a system-managed Desktop file exists (`/etc/claude-desktop/managed-settings.json` on Linux, managed preferences on macOS), `splice desktop on` refuses because system policy overrides the local library.

---

## 4. Model Picker, `code_window` / `code_window_1m`, and `behavesAs` / `maxEffort`

- **Code-tab context windows:** Desktop's Code tab uses a **200,000-token** window by default, or **1,000,000 tokens** when picked as a 1M variant. Splice scales reported usage counts so Code compacts relative to each model's real window, while discovery still publishes the real ceiling in `max_input_tokens`.
  - If your Desktop build uses different windows, configure `code_window` and `code_window_1m` in `splice.toml`. A model is offered a 1M variant when its real window reaches `code_window_1m`. **Restart the daemon (`splice restart`) AND quit/reopen Desktop** after changing them.
- **Reasoning selector (`behavesAs` and `maxEffort`):** Desktop 6.28899.2 builds its reasoning selector from `inferenceModels` (`behavesAs` + `maxEffort`) rather than discovery's `thinking` field.
  - For non-Claude models with named effort levels, Splice sets `behavesAs` to the newest served Claude Opus model and `maxEffort` to the model's cap across `low`, `medium`, `high`, `xhigh`, `max`.
  - Without a served Claude Opus model, that projection cannot render the reasoning selector for non-Claude models.
  - `maxEffort` is a ceiling over Desktop's ordered sequence and cannot represent gaps, `minimal`, or `ultra`; compare against `GET /door/v1/models` when verifying exact provider levels.

---

## 5. Managed Code-Tab Wrapper (`processWrapper` + `parentSettingsBehavior`)

Live model switching in the Code tab and Antigravity (`agy`) in Code require `seatd-pipe` plus **Claude Code's** administrator-owned managed settings file (distinct from `/etc/claude-desktop/`):

- Linux: `/etc/claude-code/managed-settings.json`
- macOS: `/Library/Application Support/ClaudeCode/managed-settings.json`

Required keys:

```json
{
  "processWrapper": "<state>/desktop-launch",
  "parentSettingsBehavior": "merge"
}
```

- **Why `"parentSettingsBehavior": "merge"` matters:** When managed settings exist and Desktop connects with a gateway key (not interactive claude.ai sign-in), Claude Code defaults to `"first-wins"`, which drops Desktop's 3P policy in Code sessions and triggers `[custom-3p] configuration warning` ("The policy from your inference configuration isn't fully applied on this computer").
- **Check without guessing:** Run `splice desktop wrapper --print` or `splice desktop wrapper --check` (never writes root-owned files; inspects the main file and `managed-settings.d/*.json` drop-ins and prints exact instructions). After an administrator edits that file, **fully quit and reopen Claude Desktop**.

---

## 6. Essential Desktop CLI Commands

```bash
splice desktop                                 # mode, door, default model, picker, whether Desktop reloaded
splice desktop --json                          # machine-readable Desktop state
splice desktop on [--model <id>] [--yes]       # enable 3P gateway mode (then quit + reopen Desktop)
splice desktop off                             # restore previous Desktop config (then quit + reopen Desktop)
splice desktop rotate-key                      # rotate Desktop key only (does not touch terminal or mgmt keys)
splice desktop wrapper --check                 # verify managed processWrapper and parentSettingsBehavior
splice launch claude-desktop                   # run isolated Claude (Splice) beside your personal Desktop
```
