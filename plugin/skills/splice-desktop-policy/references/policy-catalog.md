# Claude Code Desktop Policy Catalog & Merge Semantics

Authoritative reference derived directly from `DesktopPolicyCatalog.kt`, `DesktopPolicyKind.kt`, `DesktopPolicy.kt`, `ClaudeCodeSetup.kt`, `DesktopPolicyLayers.kt`, and the shipped [ccd-policy.json](ccd-policy.json).

## 1. All 5 Groups & 34 Editable Policy Keys

Every key below can be inspected via `GET /api/desktop/policy` and overridden via **Console -> Settings -> Claude Code Desktop Policy** or `PATCH /api/desktop/policy` (persisted in `~/.splice/state/desktop-policy-overrides.json`). Passing `null` in `PATCH` resets that key to its underlying default.

### Group 1: `surfaces` ("Surfaces") — 9 keys

| Key | Label | Type / Values | Shipped default | Description |
| --- | --- | --- | --- | --- |
| `desktopHome` | Home | `enum`: `standard`, `simple`, `no-vm`, `off` | `"standard"` | What Desktop opens on; `no-vm` runs Cowork without its VM |
| `isClaudeCodeForDesktopEnabled` | Code tab | `boolean` | `true` | Claude Code inside Desktop |
| `projectsEnabled` | Projects | `boolean` | `true` | Chat and Cowork projects |
| `scheduledTasksEnabled` | Scheduled tasks | `boolean` | `true` | Tasks that run on a schedule |
| `skillCreationEnabled` | Skill creation | `boolean` | `true` | Desktop may write new skills |
| `artifactsEnabled` | Artifacts | `boolean` | `true` | Allow interactive Artifacts in Chat |
| `artifactsDesignEnabled` | Design | `boolean` | `true` | Allow local Design canvases (requires Artifacts) |
| `artifactsSlidesEnabled` | Slides | `boolean` | `true` | Allow local Slides decks (requires Artifacts) |
| `artifactsDesignSystemPlugins` | Design systems | `plugin_refs` (array, max 200 entries; see §2) | unset (`null`) | Design system plugins for Design canvases (`name@marketplace`) |

### Group 2: `code` ("Code & models") — 5 keys

| Key | Label | Type / Values | Shipped default | Description |
| --- | --- | --- | --- | --- |
| `defaultModelEffort` | Default effort | `enum`: `low`, `medium`, `high`, `xhigh`, `max` | `"high"` (or Claude Code `effortLevel`) | Effort a new session starts at |
| `modelPrefer1mContext` | Prefer 1M context | `boolean` | `true` | Use the long window where a model has one |
| `codeDefaultPermissionMode` | Permission mode | `enum`: `default` (alias of `manual`), `acceptEdits`, `plan`, `auto`, `dontAsk`, `bypassPermissions` | unset (`null`, or Claude Code `permissions.defaultMode` with `"default"` -> `"manual"`) | How Code asks first |
| `autoModeEnabled` | Auto mode | `boolean` | `true` (built-in floor) | Code sessions may run in auto mode |
| `promptSuggestionEnabled` | Prompt suggestions | `boolean` | `true` (or Claude Code `promptSuggestionEnabled`) | Suggest the next prompt |

### Group 3: `extensions` ("MCP, extensions & plugins") — 7 keys

| Key | Label | Type / Values | Shipped default | Description |
| --- | --- | --- | --- | --- |
| `isDesktopExtensionEnabled` | Desktop extensions | `boolean` | `true` | Install `.mcpb` extensions |
| `isLocalDevMcpEnabled` | Local MCP servers | `boolean` | `true` | Servers from Desktop's own config file |
| `mcpPersistentAlwaysAllowEnabled` | Remember Always allow | `boolean` | `true` | Keep a tool's Always allow |
| `mcpToolTimeoutSec` | MCP tool timeout | `integer`: `60`..`3600` (seconds) | `1800` | How long one MCP tool call may run |
| `allowedPluginMarketplaces` | Plugin marketplaces | `marketplaces` (array, max 200 entries; see §2) | `[{"source":"github","repo":"anthropics/claude-plugins-official"}]` + Claude Code marketplaces | GitHub repositories (`owner/repo`) or marketplace URLs |
| `userPluginMarketplacesEnabled` | Add marketplaces | `boolean` | `true` | People may add their own |
| `userPluginUploadsEnabled` | Upload plugins | `boolean` | `true` | People may upload a plugin |

### Group 4: `browser` ("Browser & network") — 4 keys

| Key | Label | Type / Values | Shipped default | Description |
| --- | --- | --- | --- | --- |
| `builtinBrowserEnabled` | Built-in browser | `boolean` | `true` | Claude's own browser tools |
| `builtinBrowserDefaultDomainPolicy` | Sites by default | `enum`: `allow`, `block` | `"allow"` | Allow or block |
| `coworkEgressAllowedHosts` | Cowork hosts | `hosts` (array, max 200 entries; see §2) | `["*"]` | Hosts Cowork may reach; `*` is all |
| `skipWebFetchPreflight` | Skip fetch check | `boolean` | `true` | Fetch pages without a preflight request |

### Group 5: `experience` ("UX & import") — 7 keys

| Key | Label | Type / Values | Shipped default | Description |
| --- | --- | --- | --- | --- |
| `toolSearchEnabled` | Tool search | `boolean` | `true` | Load tools as a session needs them |
| `keepAwakeEnabled` | Keep awake | `boolean` | `true` | Keep the computer awake during a task |
| `developerModeEnabled` | Developer mode | `boolean` | `true` | Desktop's developer tools |
| `quickEntryScreenshotsEnabled` | Quick entry screenshots | `boolean` | `true` | Attach a screenshot |
| `quickEntryFileSharingEnabled` | Quick entry files | `boolean` | `true` | Attach a file |
| `userFileUploadsEnabled` | File uploads | `boolean` | `true` | Upload files into a chat |
| `claudeAiImport` | claude.ai import | `import` object (see §2) | `{"enabled":true,"automatic3pImport":true,"bannerBehavior":"show","bannerMaxDismissals":10}` | Offer to import earlier history |

---

## 2. Complex Value Types & Validation Rules (`DesktopPolicyKind`)

- **`boolean` (`Switch`):** Strict JSON boolean (`true` or `false`; string `"true"` is rejected).
- **`enum` (`Choice`):** Exact JSON string from the options list or a declared `aliases` key. Permission mode accepts `default` and writes `manual`.
- **`integer` (`WholeNumber`):** Strict JSON integer (not a quoted string) within `[min, max]`.
- **`hosts` (`Hosts`):** JSON array of up to **200** strings. Each entry (max 253 chars) must be `*`, a hostname (`example.com`), or a wildcard hostname (`*.example.com`), with an optional TCP port `:1`..`:65535`.
- **`plugin_refs` (`PluginRefs`):** JSON array of up to **200** strings (max 256 chars each) formatted as `name@marketplace` (letters, digits, `_`, `.`, `-` on each side of `@`).
- **`marketplaces` (`Marketplaces`):** JSON array of up to **200** JSON objects. Each entry requires `source` plus its matching address key, and optional non-blank string `ref` and `path` (no extra keys):
  - `{"source": "github", "repo": "owner/repo", "ref?": "...", "path?": "..."}`
  - `{"source": "url", "url": "https://...", "ref?": "...", "path?": "..."}`
  - `{"source": "git", "url": "https://...|ssh://...|git@...", "ref?": "...", "path?": "..."}`
  - **No credentials allowed:** Any `http(s)` URL with `user@` or any URL (including `ssh://`) with `user:pass@` is refused (`a marketplace address can't carry a credential`).
- **`import` (`Import`):** Non-empty JSON object containing one or more of:
  - `enabled`: `boolean`
  - `automatic3pImport`: `boolean`
  - `bannerBehavior`: `"off"` | `"detect"` | `"show"`
  - `bannerMaxDismissals`: `integer` `1`..`10`
  - Unknown sub-keys are refused. Omitted sub-keys inherit the base `ccd-policy.json` values during merge.

---

## 3. All 15 Locked Splice-Owned Keys

These keys are managed exclusively by Splice. `PATCH /api/desktop/policy` lists each locked key in `keys` without changing it. Valid siblings still apply; if none are valid the status is `400`:

| Key | Owned by Splice for |
| --- | --- |
| `inferenceProvider` | 3P gateway provider identity |
| `inferenceGatewayBaseUrl` | Local Splice door URL (`http://127.0.0.1:<control_port>/door`) |
| `inferenceGatewayAuthScheme` | Gateway auth scheme for Desktop requests |
| `inferenceCredentialHelper` | Path to `<state>/desktop-credential` (supplies Desktop key without writing secrets to Desktop files) |
| `inferenceCredentialHelperTtlSec` | Credential helper refresh TTL |
| `inferenceCustomHeaders` | Marks requests with `X-Splice-Caller: desktop` so turns map to Desktop's context window and accounting |
| `inferenceModels` | Generated picker catalog projection (`behavesAs`, `maxEffort`, labels, 1M variants) |
| `deploymentMode` | Standing value `"3p"` so Desktop opens directly on Splice without showing a claude.ai chooser |
| `disableDeploymentModeChooser` | Standing value `true` (compatibility key for Desktop versions older than 4.16336) |
| `modelDiscoveryEnabled` | Standing value `true` so Desktop joins `GET /door/v1/models` metadata |
| `inferenceGatewayAutoModeServerChecks` | Standing value `false` so auto mode runs without Anthropic server checks |
| `inferenceModelPricingEnabled` | Shipped `false` (Splice handles pricing/budgets locally) |
| `inferenceStreamIdleTimeoutSec` | Shipped `900` s stream idle timeout |
| `claudeCodeProcessWrapperEnabled` | Shipped `true` to enable the managed Code-tab launcher |
| `deploymentDisplayName` | Shipped `"Splice"` |

---

## 4. Exact Merge & Reset Semantics (`ccd-policy.json` + Carry-Over + Overrides)

1. **Base policy (`DesktopPolicyLayers.base()`):**
   ```text
   given()  +  ccd-policy.json  +  ClaudeCodeSetup carry-over
   ```
   - `given()` provides `projectsEnabled: true` and `autoModeEnabled: true`.
   - `ccd-policy.json` overlays its flat keys.
   - `ClaudeCodeSetup` overlays `defaultModelEffort` (`effortLevel`), `codeDefaultPermissionMode` (`permissions.defaultMode`, mapping `"default"` -> `"manual"`), `promptSuggestionEnabled`, and appends unique marketplaces (case-insensitive `source + address` deduplication) to `allowedPluginMarketplaces`.
2. **Effective policy (`DesktopPolicyLayers.effective()`):**
   - Overlays valid keys from `<state>/desktop-policy-overrides.json` onto `base()`.
   - For `claudeAiImport`, merges override sub-keys onto `base().claudeAiImport` so overriding a single sub-key (e.g. `{"claudeAiImport": {"bannerBehavior": "off"}}`) preserves the other three sub-keys.
3. **Publishing to Desktop's applied configuration:**
   - A configuration created by `splice desktop on` is written whole from `effective()` + `standing()` + gateway connection + `inferenceModels`.
   - A user-created configuration that points at Splice's door is **filled, not clobbered**: unset keys get `effective()` + `standing()`, missing marketplaces and missing `claudeAiImport` sub-keys are added, and `X-Splice-Caller: desktop` is ensured in `inferenceCustomHeaders`.
   - When an override is explicitly saved or reset via `PATCH /api/desktop/policy`, `DesktopPolicyLayers.forced()` applies the new override values and restores any reset (`null`) keys back to `base()` (or removes a key if `base()` leaves it unset, such as `codeDefaultPermissionMode`).
   - Desktop reads the updated file on its next full launch (`restart_required: true` until then).
