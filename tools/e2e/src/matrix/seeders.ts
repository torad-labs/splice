// Shared Golden State Seeders for Splice's Zero-Override Convention & Supervisor E2E Suites.
// Every path written into configs, symlinks, or Desktop metadata uses `guestHome` (`/home/tester`
// inside Linux `bwrap` namespaces, or the APFS-cloned `$HOME` on macOS) so zero `SPLICE_*` path
// overrides are required in `pure_convention` cells.

import {
  chmodSync,
  constants,
  copyFileSync,
  cpSync,
  existsSync,
  linkSync,
  mkdirSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { basename, dirname, join } from "node:path";
import { shimMarkers } from "../../../release/src/lib/shim.ts";
import { seatdFixture } from "../../../release/test/seatd-fixture.ts";
import { currentSeatdPlatform, packagedArtifacts } from "../../test/env-e2e-harness.ts";
import { stageReleaseDigests } from "./in-cell-mocks.ts";
import type { SpliceConventionRow } from "./pict-generator.ts";

export interface MatrixSharedBundle {
  readonly repoRoot: string;
  readonly jarPath: string;
  readonly shimFile: string;
  readonly installerPath: string;
  readonly gatewayVersion: string;
  readonly previousVersion: string;
  readonly shimVersion: string;
  readonly seatdVersion: string;
  readonly seatdAsset: string;
  readonly seatdPinFile: string;
  readonly seatdArchiveDir: string;
  readonly seatdPayloadDir: string;
  readonly seatdAssets: Record<string, { readonly path: string; readonly sha256: string }>;
  readonly wireClaudeScript: string;
  readonly inCellMocksScript: string;
}

export function buildMatrixSharedBundle(scratchRoot: string): MatrixSharedBundle {
  const { repoRoot, jarPath: sourceJar, shimFile, installerPath } = packagedArtifacts();
  const markers = shimMarkers(shimFile);
  if (markers instanceof Error) throw markers;

  // The build output may be across filesystems and must never be writable through a
  // guest. Snapshot it once on the same temp volume as the homes; installations replace
  // directory entries, not bytes in the read-only jar shared by the live and slot names.
  const sharedRo = join(scratchRoot, "shared-ro");
  mkdirSync(sharedRo, { recursive: true });
  const jarPath = join(scratchRoot, "splice.jar");
  copyFileSync(sourceJar, jarPath, constants.COPYFILE_FICLONE);
  chmodSync(jarPath, 0o444);
  const digests = stageReleaseDigests(jarPath, shimFile, installerPath);
  // Portable manifests name the original staging path; bwrap mounts shared-ro.
  linkSync(digests, join(sharedRo, basename(digests)));

  const seatdDir = join(scratchRoot, "seatd");
  mkdirSync(seatdDir, { recursive: true });
  const fixture = seatdFixture(repoRoot, seatdDir);
  const seatdPinFile = join(seatdDir, "seatd-pin.json");
  writeFileSync(seatdPinFile, JSON.stringify(fixture.pin, null, 2) + "\n");

  const seatdAssets: Record<string, { readonly path: string; readonly sha256: string }> = {};
  for (const row of Object.values(fixture.pin.platforms)) {
    seatdAssets[row.asset] = {
      path: join(fixture.upstream, row.asset),
      sha256: row.sha256,
    };
  }
  const platform = currentSeatdPlatform();
  const seatdAsset = fixture.pin.platforms[platform].asset;
  const previousVersion = markers.gateway === "0.6.4" ? "0.6.3" : "0.6.4";

  return {
    repoRoot,
    jarPath,
    shimFile,
    installerPath,
    gatewayVersion: markers.gateway,
    previousVersion,
    shimVersion: markers.shim,
    seatdVersion: fixture.pin.version,
    seatdAsset,
    seatdPinFile,
    seatdArchiveDir: fixture.upstream,
    seatdPayloadDir: join(fixture.payloadRoot, `seatd-${fixture.pin.version}-${platform}`),
    seatdAssets,
    wireClaudeScript: join(repoRoot, "tools/e2e/src/matrix/real-wire-claude.ts"),
    inCellMocksScript: join(repoRoot, "tools/e2e/src/matrix/in-cell-mocks.ts"),
  };
}

export interface CellSeedContext {
  readonly bundle: MatrixSharedBundle;
  /** Host filesystem path to the cell's `$HOME` directory. */
  readonly hostHome: string;
  /** Path `$HOME` has inside the cell (`/home/tester` in Linux bwrap, `hostHome` on macOS). */
  readonly guestHome: string;
  /** Host path to `/etc/claude-code` view. */
  readonly hostEtcClaudeCode: string;
  /** Guest path to `/etc/claude-code` (`/etc/claude-code` in Linux bwrap). */
  readonly guestEtcClaudeCode: string;
  /** Host path to `/etc/claude-desktop` view. */
  readonly hostEtcClaudeDesktop: string;
  /** Host path to Desktop binary dir (`/opt/Claude` on Linux bwrap, `<macApps>/Claude.app/Contents/MacOS` on macOS). */
  readonly hostDesktopBinDir: string;
  /** Host path to cell tools dir on PATH. */
  readonly hostTools: string;
  /** Guest path to cell tools dir on PATH. */
  readonly guestTools: string;
  /** Host path to cell output dir. */
  readonly hostOut: string;
  /** Guest path to cell output dir. */
  readonly guestOut: string;
}

export interface UserBaselineSnapshot {
  readonly settingsBefore: string;
  readonly claudeJsonBefore: string;
  readonly personalSkillBefore: string;
  readonly externalSkillBefore: string;
  readonly primaryDesktopMetaBefore: string | null;
}

/** Installs `claude` (real-wire HTTP SSE client), `gh` guard stub, `sudo` wrapper, and Desktop stub. */
export function seedCellTools(ctx: CellSeedContext): void {
  const bunBin = process.execPath;

  // 1. Real-wire Claude Code client stand-in (speaks real HTTP SSE + executes SessionStart hooks).
  const claudeWrapper = join(ctx.hostTools, "claude");
  writeFileSync(
    claudeWrapper,
    `#!/bin/sh\nexec "${bunBin}" "${ctx.bundle.wireClaudeScript}" "$@"\n`,
    { mode: 0o755 },
  );

  // 2. `gh` guard stub — logs if any offline Cloudflare-R2 flow unexpectedly falls back to GitHub CLI.
  const ghStub = join(ctx.hostTools, "gh");
  writeFileSync(
    ghStub,
    `#!/bin/sh\necho "$@" >> "${ctx.guestOut}/gh.log"\nexit 1\n`,
    { mode: 0o755 },
  );

  // 3. Controlled `sudo` stand-in for read-only `/etc/claude-code` managed-settings merges.
  const sudoStub = join(ctx.hostTools, "sudo");
  writeFileSync(
    sudoStub,
    [
      "#!/bin/sh",
      `echo "$@" >> "${ctx.guestOut}/sudo.log"`,
      'while [ $# -gt 0 ]; do',
      '  case "$1" in',
      "    -n|-k|-E) shift ;;",
      "    --) shift; break ;;",
      "    -*) shift ;;",
      "    *) break ;;",
      "  esac",
      "done",
      `was_ro=0`,
      `if [ -d "${ctx.guestEtcClaudeCode}" ] && [ ! -w "${ctx.guestEtcClaudeCode}" ]; then`,
      `  was_ro=1`,
      `  chmod 0755 "${ctx.guestEtcClaudeCode}" 2>/dev/null || true`,
      `fi`,
      '"$@"',
      "rc=$?",
      'if [ "$was_ro" = 1 ]; then',
      `  chmod 0555 "${ctx.guestEtcClaudeCode}" 2>/dev/null || true`,
      "fi",
      "exit $rc",
    ].join("\n") + "\n",
    { mode: 0o755 },
  );

  // 4. Desktop binary at `/opt/Claude/claude-desktop` (Linux bwrap) or `Claude.app/Contents/MacOS/Claude` (macOS).
  mkdirSync(ctx.hostDesktopBinDir, { recursive: true });
  const desktopBinName = process.platform === "darwin" ? "Claude" : "claude-desktop";
  writeFileSync(
    join(ctx.hostDesktopBinDir, desktopBinName),
    [
      "#!/bin/sh",
      `printf '%s\\n' "$*" >> "${ctx.guestOut}/desktop-launch.log"`,
      `env | grep -E '^(XDG_CONFIG_HOME|CLAUDE_SPLICE_DESKTOP|CHROME_DESKTOP)=' | sort >> "${ctx.guestOut}/desktop-env.log" || true`,
      "exit 0",
    ].join("\n") + "\n",
    { mode: 0o755 },
  );
}

/** Seeds rich pre-existing user `~/.claude` state (including an external symlinked project skill #866). */
export function seedRichUserClaudeFiles(ctx: CellSeedContext): Omit<UserBaselineSnapshot, "primaryDesktopMetaBefore"> {
  const claudeDir = join(ctx.hostHome, ".claude");
  const personalSkillDir = join(claudeDir, "skills", "user-own-skill");
  const workDir = join(ctx.hostHome, "work");
  const externalSkillStore = join(ctx.hostHome, "shared-company-skills", "compliance-check");
  const projectSkillsDir = join(workDir, ".claude", "skills");

  mkdirSync(personalSkillDir, { recursive: true });
  mkdirSync(externalSkillStore, { recursive: true });
  mkdirSync(projectSkillsDir, { recursive: true });

  const settingsBefore =
    JSON.stringify(
      {
        theme: "dark",
        alwaysThinkingEnabled: true,
        permissions: { allow: ["Bash(git status)"] },
        env: { USER_CUSTOM_FLAG: "keep-intact" },
        hooks: {
          PreToolUse: [{ matcher: "Bash", hooks: [{ type: "command", command: "true" }] }],
        },
      },
      null,
      2,
    ) + "\n";

  const claudeJsonBefore =
    JSON.stringify(
      {
        mcpServers: {
          "personal-notes-mcp": { command: "/usr/bin/env", args: ["true"] },
        },
        projects: {
          [`${ctx.guestHome}/work`]: { hasTrustDialogAccepted: true },
        },
      },
      null,
      2,
    ) + "\n";

  const personalSkillBefore = "# User Personal Skill\nMust never be modified or deleted by Splice.\n";
  const externalSkillBefore = "# External Symlinked Skill (#866)\nLives outside the repo checkout.\n";

  writeFileSync(join(claudeDir, "settings.json"), settingsBefore);
  writeFileSync(join(ctx.hostHome, ".claude.json"), claudeJsonBefore);
  writeFileSync(join(personalSkillDir, "SKILL.md"), personalSkillBefore);
  writeFileSync(join(externalSkillStore, "SKILL.md"), externalSkillBefore);
  symlinkSync(
    join(ctx.guestHome, "shared-company-skills", "compliance-check"),
    join(projectSkillsDir, "compliance-check"),
  );

  return {
    settingsBefore,
    claudeJsonBefore,
    personalSkillBefore,
    externalSkillBefore,
  };
}

export function installSpliceFilesIntoHome(
  ctx: CellSeedContext,
  options: { readonly version?: string; readonly xdgDataRel?: string } = {},
): void {
  const dataRel = options.xdgDataRel ?? ".local/share";
  const hostShare = join(ctx.hostHome, dataRel, "splice");
  const guestShare = join(ctx.guestHome, dataRel, "splice");
  const hostBin = join(ctx.hostHome, ".local", "bin");
  mkdirSync(hostShare, { recursive: true });
  mkdirSync(hostBin, { recursive: true });

  const ver = options.version ?? ctx.bundle.gatewayVersion;
  linkSync(ctx.bundle.jarPath, join(hostShare, "splice.jar"));
  copyFileSync(ctx.bundle.shimFile, join(hostShare, "splice-launch"));
  chmodSync(join(hostShare, "splice-launch"), 0o755);

  const relDir = join(hostShare, "releases", ver);
  mkdirSync(relDir, { recursive: true });
  linkSync(ctx.bundle.jarPath, join(relDir, "splice.jar"));
  copyFileSync(ctx.bundle.shimFile, join(relDir, "splice-launch"));
  chmodSync(join(relDir, "splice-launch"), 0o755);

  symlinkSync(ver, join(hostShare, "releases", "current"));
  writeFileSync(join(hostShare, "managed-install"), `${ver}\n`);
  symlinkSync(join(guestShare, "splice-launch"), join(hostBin, "splice"));
  symlinkSync(join(guestShare, "splice-launch"), join(hostBin, "claude-splice"));
}

export interface ResolvedCellExpectations {
  readonly expectedConfigFileHost: string;
  readonly expectedConfigFileGuest: string;
  readonly expectedStateDirHost: string;
  readonly expectedStateDirGuest: string;
  readonly expectedControlPort: number;
  readonly expectedHeadPort: number;
  readonly baseline: UserBaselineSnapshot;
}

/**
 * Seeds all 4 pre-execution axes (`footprint`, `configLayout`, `systemPolicy`, and user baseline)
 * onto `ctx` and returns the exact expected resolved paths/ports for assertions.
 */
export function seedMatrixCellState(
  ctx: CellSeedContext,
  row: SpliceConventionRow,
  options: { readonly fallbackControlPort?: number; readonly fallbackHeadPort?: number } = {},
): ResolvedCellExpectations {
  seedCellTools(ctx);
  const userBase = seedRichUserClaudeFiles(ctx);

  const xdgCfgRel = row.configLayout === "custom_xdg" ? ".xdg-cfg" : ".config";
  // `install.sh`, `splice-launch`, and `InstallPaths.kt` always place Splice's own binaries under
  // `$HOME/.local/share/splice` unless `SPLICE_SHARE_DIR` overrides it (while `XDG_CONFIG_HOME`
  // moves `splice.toml` and Desktop config, and `XDG_DATA_HOME` moves `systemd/user` and `.desktop`).
  const shareRel = ".local/share";

  const expectedControlPort =
    options.fallbackControlPort ?? (row.configLayout === "custom_port_in_toml" ? 3196 : 3096);
  const expectedHeadPort = options.fallbackHeadPort ?? (expectedControlPort === 3096 ? 3104 : 3204);

  const expectedConfigFileHost = join(ctx.hostHome, xdgCfgRel, "splice", "splice.toml");
  const expectedConfigFileGuest = join(ctx.guestHome, xdgCfgRel, "splice", "splice.toml");

  const stateRel =
    row.footprint === "legacy_claude_codex" || row.footprint === "dual_root_empty_new"
      ? ".claude-codex/state"
      : row.configLayout === "toml_tilde_state_dir"
        ? "custom-splice-state"
        : ".splice/state";

  const expectedStateDirHost = join(ctx.hostHome, stateRel);
  const expectedStateDirGuest = join(ctx.guestHome, stateRel);

  // ── Axis 1: Footprint ──────────────────────────────────────────────────────────────────────────
  let primaryDesktopMetaBefore: string | null = null;

  if (row.footprint === "legacy_claude_codex" || row.footprint === "dual_root_empty_new") {
    const legacyState = join(ctx.hostHome, ".claude-codex", "state");
    mkdirSync(legacyState, { recursive: true });
    writeFileSync(join(legacyState, "mgmt-key"), "legacy-adopted-mgmt-key-0123456789abcdef\n", { mode: 0o600 });
    writeFileSync(join(legacyState, "config.json"), '{"maxQueued":"48"}\n', { mode: 0o600 });
    writeFileSync(
      join(legacyState, "mockchat-perf.jsonl"),
      '{"ts":1790000000000,"head":"mockchat","ttfbMs":42,"totalMs":110}\n',
      { mode: 0o600 },
    );
    if (row.footprint === "dual_root_empty_new") {
      // Oct 4 bug ("A DIRECTORY IS NOT STATE"): an empty ~/.splice/state beside a keyed ~/.claude-codex/state
      // must be passed over in favor of ~/.claude-codex/state!
      mkdirSync(join(ctx.hostHome, ".splice", "state"), { recursive: true });
    }
    if (row.surface !== "piped_install_and_door_turn") {
      installSpliceFilesIntoHome(ctx, { xdgDataRel: shareRel });
    }
  } else if (row.footprint === "v064_multi_head") {
    installSpliceFilesIntoHome(ctx, { version: ctx.bundle.previousVersion, xdgDataRel: shareRel });
    const hostShare = join(ctx.hostHome, shareRel, "splice");
    const guestShare = join(ctx.guestHome, shareRel, "splice");
    const hostBin = join(ctx.hostHome, ".local", "bin");
    // Link Java into $SHARE_DIR/java so `minimal_path_linked_java` exercises linked-runtime resolution.
    const realJava = Bun.which("java");
    if (realJava) symlinkSync(realJava, join(hostShare, "java"));
    for (const legacyCmd of ["claudex", "claude-mockchat"]) {
      symlinkSync(join(guestShare, "splice-launch"), join(hostBin, legacyCmd));
    }
    mkdirSync(expectedStateDirHost, { recursive: true });
    writeFileSync(join(expectedStateDirHost, "mgmt-key"), "v064-preserved-mgmt-key-0123456789abcdef\n", {
      mode: 0o600,
    });
  } else if (row.footprint === "corrupt_desktop_and_stale_lock") {
    if (row.surface !== "piped_install_and_door_turn") {
      installSpliceFilesIntoHome(ctx, { xdgDataRel: shareRel });
    }
    mkdirSync(expectedStateDirHost, { recursive: true });
    // Dead PID lock file that a fresh daemon start / status must recover cleanly from.
    writeFileSync(join(expectedStateDirHost, "daemon.lock"), "999998\n", { mode: 0o600 });
    writeFileSync(join(expectedStateDirHost, "desktop.json"), '{"on":false}\n', { mode: 0o600 });

    const primaryDesktopDir =
      process.platform === "darwin"
        ? join(ctx.hostHome, "Library", "Application Support", "Claude-3p", "configLibrary")
        : join(ctx.hostHome, xdgCfgRel, "Claude-3p", "configLibrary");
    const besideDesktopDir =
      process.platform === "darwin"
        ? join(ctx.hostHome, "Library", "Application Support", "claude-splice", "Claude-3p", "configLibrary")
        : join(ctx.hostHome, xdgCfgRel, "claude-splice", "Claude-3p", "configLibrary");

    mkdirSync(primaryDesktopDir, { recursive: true });
    mkdirSync(besideDesktopDir, { recursive: true });
    primaryDesktopMetaBefore =
      JSON.stringify({ appliedId: null, hybridPointer: { mode: "legacy" }, entries: [] }, null, 2) + "\n";
    writeFileSync(join(primaryDesktopDir, "_meta.json"), primaryDesktopMetaBefore);
    writeFileSync(
      join(besideDesktopDir, "_meta.json"),
      JSON.stringify({
        appliedId: "splice-side-by-side",
        entries: [{ id: "splice-side-by-side", name: "Splice" }],
      }) + "\n",
    );
    writeFileSync(
      join(besideDesktopDir, "splice-side-by-side.json"),
      JSON.stringify({
        deploymentMode: "3p",
        inferenceProvider: "gateway",
        inferenceGatewayBaseUrl: `http://127.0.0.1:${expectedControlPort}/door`,
      }) + "\n",
    );
  } else if (row.surface !== "piped_install_and_door_turn") {
    // `fresh` footprint on a post-install surface: lay base installed binaries + linked java.
    installSpliceFilesIntoHome(ctx, { xdgDataRel: shareRel });
    const realJava = Bun.which("java");
    if (realJava) {
      const javaLink = join(ctx.hostHome, shareRel, "splice", "java");
      if (!existsSync(javaLink)) symlinkSync(realJava, javaLink);
    }
  }

  // Ensure `minimal_path_linked_java` always has `~/.local/share/splice/java` linked on post-install rows.
  if (row.shellEnv === "minimal_path_linked_java") {
    const javaLink = join(ctx.hostHome, shareRel, "splice", "java");
    const realJava = Bun.which("java");
    if (realJava && !existsSync(javaLink)) {
      mkdirSync(dirname(javaLink), { recursive: true });
      symlinkSync(realJava, javaLink);
    }
  }

  // ── Axis 4: System Policy & seatd Presence ─────────────────────────────────────────────────────
  if (row.systemPolicy === "external_seatd_on_path") {
    // Regression #1010: seatd installed outside Splice (e.g. /usr/local/bin / tools PATH) with NO
    // bundled ~/.local/share/splice/seatd directory must be detected as installed!
    cpSync(ctx.bundle.seatdPayloadDir, join(ctx.hostTools, "ext-seatd"), {
      recursive: true,
      verbatimSymlinks: true,
    });
    symlinkSync(join(ctx.guestTools, "ext-seatd", "seatd"), join(ctx.hostTools, "seatd"));
    symlinkSync(join(ctx.guestTools, "ext-seatd", "seat"), join(ctx.hostTools, "seat"));
  } else {
    // Bundled seatd opted-in (except on fresh piped_install_and_door_turn where install.sh runs first).
    if (row.surface !== "piped_install_and_door_turn") {
      const hostShare = join(ctx.hostHome, shareRel, "splice");
      const guestShare = join(ctx.guestHome, shareRel, "splice");
      const hostBin = join(ctx.hostHome, ".local", "bin");
      const targetSeatdDir = join(hostShare, "seatd", ctx.bundle.seatdVersion);
      mkdirSync(dirname(targetSeatdDir), { recursive: true });
      cpSync(ctx.bundle.seatdPayloadDir, targetSeatdDir, { recursive: true, verbatimSymlinks: true });
      for (const link of ["seatd", "seat"]) {
        const linkDest = join(hostBin, link);
        if (!existsSync(linkDest)) {
          symlinkSync(join(guestShare, "seatd", ctx.bundle.seatdVersion, link), linkDest);
        }
      }
      mkdirSync(expectedStateDirHost, { recursive: true });
      writeFileSync(join(expectedStateDirHost, "seatd.json"), '{"choice":"opted_in"}\n');
    }
  }

  if (row.systemPolicy === "code_mdm_org_policy") {
    mkdirSync(ctx.hostEtcClaudeCode, { recursive: true });
    writeFileSync(
      join(ctx.hostEtcClaudeCode, "managed-settings.json"),
      JSON.stringify({ orgPolicyKey: "corp-retain-me", parentSettingsBehavior: "first-wins" }, null, 2) + "\n",
      { mode: 0o644 },
    );
    chmodSync(ctx.hostEtcClaudeCode, 0o555);
  } else if (row.systemPolicy === "desktop_mdm_locked") {
    mkdirSync(ctx.hostEtcClaudeDesktop, { recursive: true });
    writeFileSync(
      join(ctx.hostEtcClaudeDesktop, "managed-settings.json"),
      JSON.stringify({ allowThirdPartyInference: false, managedBy: "CorpMDM" }, null, 2) + "\n",
      { mode: 0o644 },
    );
    chmodSync(ctx.hostEtcClaudeDesktop, 0o555);
  }

  return {
    expectedConfigFileHost,
    expectedConfigFileGuest,
    expectedStateDirHost,
    expectedStateDirGuest,
    expectedControlPort,
    expectedHeadPort,
    baseline: {
      ...userBase,
      primaryDesktopMetaBefore,
    },
  };
}

/** Writes a live loopback-mock-backed `splice.toml` matching `row.configLayout` and `row.footprint`. */
export function writeCellTopologyToml(
  configFileHost: string,
  row: SpliceConventionRow,
  ports: {
    readonly controlPort: number;
    readonly headPort: number;
    readonly codexPort: number;
    readonly chatBaseUrl: string;
    readonly responsesBaseUrl: string;
  },
  explicitPortOverride = false,
): string {
  const daemonLines: string[] = ["[daemon]", "auto_update = false"];
  if (row.configLayout === "custom_port_in_toml" || explicitPortOverride) {
    daemonLines.push(`control_port = ${ports.controlPort}`);
  }
  if (row.configLayout === "toml_tilde_state_dir") {
    daemonLines.push('state_dir = "~/custom-splice-state"');
  }

  const lines: string[] = [
    ...daemonLines,
    "",
    "[providers.mockchat]",
    'dialect = "openai-chat"',
    `base_url = "${ports.chatBaseUrl}"`,
    'auth = { kind = "api-key", env = "E2E_MATRIX_KEY" }',
    "[[providers.mockchat.models]]",
    'id = "mock-chat"',
    'label = "Matrix Mock Chat"',
    "context_window = 128000",
    "",
  ];

  if (row.footprint === "v064_multi_head") {
    lines.push(
      "[providers.codex]",
      'dialect = "openai-responses"',
      `base_url = "${ports.responsesBaseUrl}"`,
      'auth = { kind = "api-key", env = "E2E_MATRIX_KEY" }',
      "[[providers.codex.models]]",
      'id = "gpt-5-codex"',
      'label = "Matrix Mock Codex"',
      "context_window = 272000",
      "",
      "[heads.claudex]",
      'provider = "codex"',
      `port = ${ports.codexPort}`,
      'discovery_prefix = "claude-codex--"',
      'pinned_model = "gpt-5-codex"',
      "[heads.claudex.claude]",
      'command = "claudex"',
      "",
    );
  }

  lines.push(
    "[heads.mockchat]",
    'provider = "mockchat"',
    `port = ${ports.headPort}`,
    'discovery_prefix = "claude-mockchat--"',
    'pinned_model = "mock-chat"',
    "[heads.mockchat.claude]",
    'command = "claude-mockchat"',
    "",
  );

  const text = lines.join("\n");
  mkdirSync(dirname(configFileHost), { recursive: true });
  writeFileSync(configFileHost, text, { mode: 0o600 });
  return text;
}
