---
name: splice-desktop-policy
description: >-
  Configure, inspect, override, and troubleshoot Claude Code Desktop Policy
  (Claude Desktop 3P managed policy, `/etc/claude-code/managed-settings.json`,
  `processWrapper`, model picker, Code-tab context windows, and the `agy` ACP
  bridge) on Splice. Make sure to use this skill whenever changing Console
  Settings Claude Code Desktop Policy (`GET/PATCH /api/desktop/policy`,
  `~/.splice/state/desktop-policy-overrides.json`), enabling 3P gateway mode
  (`splice desktop on`) or side-by-side Desktop (`splice launch claude-desktop`),
  installing or checking `processWrapper`
  (`splice desktop wrapper --install|--check|--print`), fixing
  `[custom-3p] configuration warning` or `parentSettingsBehavior: "merge"`,
  debugging `code_window`/`code_window_1m` or `behavesAs`/`maxEffort`, running
  `agy` in the Code tab via `seatd`, or troubleshooting why Claude Desktop did not
  apply policy or mode changes.
---
<!-- splice-managed: splice-plugin -->

# Claude Code Desktop Policy on Splice

When Claude Desktop runs on Splice (`splice desktop on` or `splice launch claude-desktop`), Splice configures Desktop in third-party (3P) gateway mode pointing `inferenceGatewayBaseUrl` at `http://127.0.0.1:<control_port>/door` (default `3096`) and supplies a complete flat policy object.

Complete catalog of all 5 groups, 28 editable keys, 15 locked keys, and validation rules: [references/policy-catalog.md](references/policy-catalog.md).
Exact shipped defaults JSON: [references/ccd-policy.json](references/ccd-policy.json).
For general daemon/config/provider operations, use the `splice` skill.

---

## 1. Mandatory Full-Quit Reload Rule (Read First)

> **Claude Desktop reads its applied 3P configuration, managed settings, and `claude_desktop_config.json` ONLY at startup.**
>
> After **any** policy edit (`Settings -> Claude Code Desktop Policy` or `PATCH /api/desktop/policy`), `splice desktop on|off`, `splice desktop wrapper --install`, sign-in, added provider, `code_window` edit, or MCP mode toggle, you **must fully quit Claude Desktop and reopen it** (closing the window leaves the app running with stale config).
>
> Check `restart_required` in `GET /api/desktop/policy` or run `splice desktop` to verify whether Desktop has loaded the latest published configuration.

---

## 2. 3P Gateway Mode vs Side-by-Side Profile

- **Isolated side-by-side profile, the default (`splice desktop on [--model <id>] [--yes]`):** Sets up the isolated **Claude (Splice)** profile (`~/.config/claude-splice` on Linux or `~/Library/Application Support/claude-splice` on macOS) pointed at Splice's `/door`, publishes your effective policy + model picker, and remembers the starting model — without touching your personal Claude Desktop installation or its claude.ai sign-in. It doesn't start the app: open **Claude (Splice)** from Applications or run `splice launch claude-desktop` (which does the same setup first if `on` hasn't run yet). Use `splice desktop off` to take the configuration back out.
- **Primary 3P gateway mode (`splice desktop on --replace-default [--model <id>] [--yes]`):** Switches your main Claude Desktop installation onto Splice's `/door` instead (Chat, Cowork and the Code tab), with a confirmation that names the cost first. Policy overrides from **Settings -> Claude Code Desktop Policy** automatically reach every 3P profile on the door, primary and side-by-side alike.
- **System-managed Desktop blocker:** If a system-managed Desktop file exists (`/etc/claude-desktop/managed-settings.json` on Linux, or managed preferences on macOS), both default `splice desktop on` and `splice desktop on --replace-default` refuse because system policy overrides the local `Claude-3p/configLibrary/` file.

---

## 3. Policy Layering (Lowest to Highest)

Splice builds Desktop's effective policy across five layers (`DesktopPolicyLayers` + `DesktopPolicy`):

1. **Built-in floor (`DesktopPolicy.given()`):** `projectsEnabled: true`, `autoModeEnabled: true`.
2. **Shipped defaults (`ccd-policy.json`):** Bundled in [references/ccd-policy.json](references/ccd-policy.json) — enables Chat, Cowork, Code tab, built-in browser (`allow`), projects, scheduled tasks, skill creation, extensions, local MCP servers, 30-minute MCP timeout (`1800`s), `coworkEgressAllowedHosts: ["*"]`, tool search, `modelPrefer1mContext: true`, `defaultModelEffort: "high"`, and `claudeAiImport`.
3. **Claude Code preference carry-over (read-only):** Reads `~/.claude/settings.json`, `~/.claude/settings.local.json` (local wins), and `~/.claude/plugins/known_marketplaces.json` without modifying them:
   - `effortLevel` -> `defaultModelEffort` (`low`, `medium`, `high`, `xhigh`, `max`; `auto` skipped)
   - `permissions.defaultMode` -> `codeDefaultPermissionMode` (`"default"` maps to `"manual"`; accepts `acceptEdits`, `plan`, `auto`, `dontAsk`, `bypassPermissions`)
   - `promptSuggestionEnabled` -> `promptSuggestionEnabled`
   - Reachable GitHub, git, and HTTP(S) marketplaces merge (deduplicated by `source` + address) into `allowedPluginMarketplaces`. Local folders, `sparsePaths`, and credentialed URLs are intentionally omitted.
   - **Not copied into managed policy:** Claude Code MCP servers, permission rules, status lines, and claude.ai logins (MCP servers and skills sync separately into Desktop's local profile).
4. **User overrides (`~/.splice/state/desktop-policy-overrides.json`):** Edited via **Console -> Settings -> Claude Code Desktop Policy** or `PATCH /api/desktop/policy`. Wins over layers 1–3 and publishes immediately to every 3P profile on the door. Partial `claudeAiImport` overrides merge over the base object.
5. **Locked Splice-owned keys (15 keys):** Gateway URL, credential helper, `inferenceModels`, `deploymentMode: "3p"`, `disableDeploymentModeChooser: true`, `modelDiscoveryEnabled: true`, `inferenceGatewayAutoModeServerChecks: false`, `inferenceModelPricingEnabled: false`, `inferenceStreamIdleTimeoutSec: 900`, `claudeCodeProcessWrapperEnabled: true`, `deploymentDisplayName: "Splice"`, and `X-Splice-Caller: desktop`. Never editable via overrides.

---

## 4. Reading & Changing Policy Overrides

Use **Console -> Settings -> Claude Code Desktop Policy** (`splice console`, then open Settings) or `/api/desktop/policy` with the loopback management key (`~/.splice/state/mgmt-key`, never printed):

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

# Reset a key back to its underlying default (layers 1-3) by passing null
curl -fsS -X PATCH \
  -H "Authorization: Bearer $(cat "${SPLICE_STATE_DIR:-$HOME/.splice/state}/mgmt-key")" \
  -H "Content-Type: application/json" \
  -d '{"defaultModelEffort":null}' \
  http://127.0.0.1:3096/api/desktop/policy
```

- **Permission mode:** `codeDefaultPermissionMode: "default"` selects Ask first (`"manual"` in Desktop); `null` removes the override. Older builds require `"manual"`. If an old build rejected a batch, resend all intended keys.
- **Per-key validation:** Check `applied` for accepted changes and resets, and `keys` for any rejections even on `200`. Locked, unknown and invalid keys keep their previous values. Malformed or entirely invalid requests return `400` and change nothing.
- **Malformed overrides file:** If `desktop-policy-overrides.json` is invalid JSON on disk, `GET` reports `overrides_error` and `PATCH` returns `409 Conflict` until fixed or moved aside.
- **Applied config location:** by default, the isolated profile's `~/.config/claude-splice/Claude-3p/configLibrary/<id>.json` (Linux) or `~/Library/Application Support/claude-splice/Claude-3p/configLibrary/<id>.json` (macOS); with `--replace-default`, `~/.config/Claude-3p/configLibrary/<id>.json` (Linux) or `~/Library/Application Support/Claude-3p/configLibrary/<id>.json` (macOS).

---

## 5. Managed `processWrapper`, `parentSettingsBehavior`, and `agy` ACP Bridge

Live model switching inside Desktop's Code tab and running Antigravity (`agy`) in Code both rely on **`seatd`** plus **Claude Code's** administrator-owned managed settings file (distinct from `/etc/claude-desktop/`):

- Linux: `/etc/claude-code/managed-settings.json`
- macOS: `/Library/Application Support/ClaudeCode/managed-settings.json`

Required keys:

```json
{
  "processWrapper": "<state>/desktop-launch",
  "parentSettingsBehavior": "merge"
}
```

- **Why `"parentSettingsBehavior": "merge"` is required:** When managed settings exist and Desktop connects with a 3P gateway key (instead of interactive claude.ai sign-in), Claude Code defaults to `"first-wins"`, which drops Desktop's 3P policy in Code sessions and triggers `[custom-3p] configuration warning` ("The policy from your inference configuration isn't fully applied on this computer").
- **Install or verify safely:**
  ```bash
  splice desktop wrapper --check      # verify processWrapper + parentSettingsBehavior (exits 0 when ready)
  splice desktop wrapper --print      # print wanted JSON and exact admin instructions
  splice desktop wrapper --install    # atomically merge both keys (preserves other admin keys + writes timestamped backup)
  ```
- **How `agy` ACP bridge works via `seatd`:** With `seatd` installed and `processWrapper` active, Desktop's Code tab routes `agy` models through `desktop-launch` -> `splice desktop acp` backed by `seatd` seats (so `agy` sessions also appear in `splice sessions` and `list_peers`). After installing `seatd` or running `splice desktop wrapper --install`, **fully quit and reopen Claude Desktop**.

---

## 6. Model Picker, `code_window` / `code_window_1m`, and `behavesAs` / `maxEffort`

- **Code-tab context windows:** Desktop's Code tab uses a **200,000-token** window by default, or **1,000,000 tokens** when picked as a 1M variant. Splice scales reported usage counts so Code compacts relative to each model's real window while discovery publishes the real ceiling in `max_input_tokens`.
  - Override defaults via `code_window` and `code_window_1m` in `splice.toml` (a model gets a 1M variant when its real window reaches `code_window_1m`). **Run `splice restart` AND fully quit/reopen Desktop** after changing them.
- **Door sessions' Claude Code folder:** `[desktop] code_config_dir = "~/.claude-door"` in `splice.toml` makes `desktop-launch` export `CLAUDE_CONFIG_DIR` as that folder for Code launches on the door only (absolute path or `~/…`). Use it when Desktop inherits a `CLAUDE_CONFIG_DIR` meant for another provider, such as an organization's managed folder. Never edit `desktop-launch` by hand: splice rewrites it whole on every lay. **Run `splice restart`** (or `splice launch claude-desktop`) so the launcher is laid again, then reopen Desktop.
- **Desktop seats' seatd group:** `[desktop] seat_group = "agents"` in `splice.toml` makes every `seatd-pipe` exec in `desktop-launch` carry `--group agents`, so new Code sessions' seats start in that seatd group and under its caps. Unset (the default) the launcher is unchanged. The name follows seatd's rule (lower-case letters, digits and `_` in runs joined by single dashes, at most 64 characters) or the daemon refuses to boot; a valid group seatd has no caps for is created without caps. `splice desktop on` lays the launcher again, with no Desktop restart: new sessions take the group, running ones stay where they started. `splice desktop wrapper --check` exits 1 while the laid launcher lacks the configured group.
- **Reasoning selector (`behavesAs` + `maxEffort`):** Desktop builds its reasoning picker from `inferenceModels` (`behavesAs` + `maxEffort`) rather than discovery's `thinking` field.
  - For non-Claude models with named effort levels, Splice sets `behavesAs` to the newest served Claude Opus model (falling back to built-in `claude-opus-4-8` when no Claude Opus is served) and `maxEffort` to the model's cap across `low`, `medium`, `high`, `xhigh`, `max`.
  - `maxEffort` is a ceiling over Desktop's ordered list and cannot represent gaps, `minimal`, or `ultra`; check `GET /door/v1/models` to verify exact provider levels.

---

## 7. Essential CLI Commands

```bash
splice desktop                                 # mode, door, default model, picker, whether Desktop reloaded
splice desktop --json                          # machine-readable Desktop state
splice desktop on [--model <id>] [--yes]       # set up isolated Claude (Splice) gateway app (open it from Applications or `splice launch claude-desktop`)
splice desktop on --replace-default [--model <id>] [--yes]  # switch your installed Claude Desktop onto splice (then quit + reopen Desktop)
splice desktop off                             # take splice's configuration back out (then quit + reopen whichever app was on splice)
splice desktop rotate-key                      # rotate Desktop key only (does not touch terminal or mgmt keys)
splice desktop wrapper --check                 # check managed processWrapper and parentSettingsBehavior
splice desktop wrapper --install               # merge managed processWrapper + parentSettingsBehavior with backup
splice launch claude-desktop                   # run isolated Claude (Splice) beside personal Desktop
```
