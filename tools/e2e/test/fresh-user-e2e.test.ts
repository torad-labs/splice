// Fresh-user end-to-end journeys over the real install.sh, packaged splice.jar, splice-launch shim,
// and live daemon across Linux and macOS (`ci/verify (packaged)` + `ci/macos`):
// 1. Clean 0.7+ install -> `claude-splice` launches on the Splice door while preserving all user
//    settings, hooks, MCPs, projects, and skills and leaving default `claude` and `~/.claude` untouched.
// 2. Stale Desktop artifacts (`hybridPointer`, `splice-side-by-side.json`, `SIDE_BY_SIDE` state) ->
//    `offer-desktop` offers upgrading and `splice desktop on` self-heals into UUID `mode: app`.
// 3. macOS Applications launcher journey (`ci/macos` / darwin): creates `Claude (Splice).app` in the
//    isolated Applications root, migrates legacy `~/Applications/Claude (Splice).app`, launches cleanly
//    under LaunchServices minimal `PATH`, and removes cleanly on `splice uninstall`.
import { afterAll, afterEach, beforeAll, describe, expect, test } from "bun:test";
import {
  chmodSync,
  cpSync,
  existsSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readlinkSync,
  rmSync,
  statSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import {
  createEnvSandbox,
  packagedArtifacts,
  runPty,
  runQuiet,
  startLoopbackR2,
  type EnvSandbox,
  type LoopbackR2,
} from "./env-e2e-harness.ts";

let scratchRoot = "";
let r2!: LoopbackR2;
let artifacts!: ReturnType<typeof packagedArtifacts>;
const activeSandboxes: EnvSandbox[] = [];

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

function newSandbox(): EnvSandbox {
  const sb = createEnvSandbox(r2);
  activeSandboxes.push(sb);
  r2.corruptSeatd = false;
  r2.resetRequests();
  return sb;
}

function seedSeatd(sb: EnvSandbox): void {
  const dir = join(sb.box.share, "seatd", r2.seatdVersion);
  cpSync(dirname(r2.fixtureProgram), dir, { recursive: true, verbatimSymlinks: true });
  for (const link of ["seatd", "seat"]) {
    symlinkSync(join(dir, link), join(sb.box.bin, link));
  }
  writeFileSync(join(sb.state, "seatd.json"), '{"choice":"opted_in"}\n');
}

function besideLibraryDir(sb: EnvSandbox): string {
  return process.platform === "darwin"
    ? join(sb.box.home, "Library", "Application Support", "claude-splice", "Claude-3p", "configLibrary")
    : join(sb.configHome, "claude-splice", "Claude-3p", "configLibrary");
}

function writeCapturingClaudeStub(sb: EnvSandbox, captureFile: string): string {
  const claudeBin = join(sb.tools, "claude");
  const script = [
    "#!/usr/bin/env bun",
    'import { existsSync, readFileSync, writeFileSync } from "node:fs";',
    'import { join } from "node:path";',
    'if (process.argv.includes("--version")) {',
    '  console.log("2.1.323 (Claude Code)");',
    "  process.exit(0);",
    "}",
    "const args = process.argv.slice(2);",
    "let overlay = null;",
    'const idx = args.indexOf("--settings");',
    "if (idx >= 0 && args[idx + 1]) {",
    "  const raw = args[idx + 1];",
    "  overlay = JSON.parse(existsSync(raw) ? readFileSync(raw, 'utf8') : raw);",
    "}",
    'const home = process.env.HOME ?? "";',
    'const settingsPath = join(home, ".claude", "settings.json");',
    'const claudeJsonPath = join(home, ".claude.json");',
    'const skillPath = join(home, ".claude", "skills", "my-custom-skill", "SKILL.md");',
    "const payload = {",
    "  argv: args,",
    "  env: {",
    "    ANTHROPIC_BASE_URL: process.env.ANTHROPIC_BASE_URL ?? null,",
    "    ANTHROPIC_AUTH_TOKEN: process.env.ANTHROPIC_AUTH_TOKEN ?? null,",
    "    ANTHROPIC_MODEL: process.env.ANTHROPIC_MODEL ?? null,",
    "    CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: process.env.CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY ?? null,",
    "    CLAUDE_CONFIG_DIR: process.env.CLAUDE_CONFIG_DIR ?? null,",
    "    DISABLE_LOGIN_COMMAND: process.env.DISABLE_LOGIN_COMMAND ?? null,",
    "    MY_USER_VAR: process.env.MY_USER_VAR ?? null,",
    "  },",
    "  overlay,",
    "  userFiles: {",
    "    settings: existsSync(settingsPath) ? JSON.parse(readFileSync(settingsPath, 'utf8')) : null,",
    "    claudeJson: existsSync(claudeJsonPath) ? JSON.parse(readFileSync(claudeJsonPath, 'utf8')) : null,",
    "    skill: existsSync(skillPath) ? readFileSync(skillPath, 'utf8') : null,",
    "  },",
    "};",
    `writeFileSync(${JSON.stringify(captureFile)}, JSON.stringify(payload, null, 2));`,
    "process.exit(0);",
  ].join("\n") + "\n";
  writeFileSync(claudeBin, script);
  chmodSync(claudeBin, 0o755);
  return script;
}

beforeAll(async () => {
  artifacts = packagedArtifacts();
  scratchRoot = mkdtempSync(join(tmpdir(), "splice-fresh-e2e-"));
  r2 = await startLoopbackR2(scratchRoot);
});

afterEach(async () => {
  r2.corruptSeatd = false;
  while (activeSandboxes.length > 0) {
    const sb = activeSandboxes.pop()!;
    await sb.cleanup();
  }
});

afterAll(() => {
  r2?.stop();
  if (scratchRoot) rmSync(scratchRoot, { recursive: true, force: true });
});

describe("Fresh-user E2E journeys", () => {
  test("1. clean install -> claude-splice reaches door with user settings, hooks, MCPs, and skills intact while default claude stays untouched", async () => {
    const sb = newSandbox();
    const captureFile = join(sb.box.dir, "claude-capture.json");
    const claudeStubBefore = writeCapturingClaudeStub(sb, captureFile);

    // Pre-seed rich user Claude Code state (settings, user hooks, user MCPs + projects, user skill).
    const claudeDir = join(sb.box.home, ".claude");
    const skillDir = join(claudeDir, "skills", "my-custom-skill");
    mkdirSync(skillDir, { recursive: true });
    const settingsPath = join(claudeDir, "settings.json");
    const claudeJsonPath = join(sb.box.home, ".claude.json");
    const skillPath = join(skillDir, "SKILL.md");

    const settingsBefore = JSON.stringify(
      {
        theme: "dark",
        alwaysThinkingEnabled: true,
        permissions: { allow: ["Bash(git status)"] },
        env: { MY_USER_VAR: "keep-me" },
        hooks: {
          PreToolUse: [{ matcher: "Bash", hooks: [{ type: "command", command: "echo user-hook" }] }],
        },
      },
      null,
      2,
    ) + "\n";
    const claudeJsonBefore = JSON.stringify(
      {
        mcpServers: {
          "my-user-mcp": { command: "/usr/bin/env", args: ["true"] },
        },
        projects: {
          "/work/demo": { hasTrustDialogAccepted: true },
        },
      },
      null,
      2,
    ) + "\n";
    const skillBefore = "# My Custom Skill\nUse this skill whenever asked.\n";

    writeFileSync(settingsPath, settingsBefore);
    writeFileSync(claudeJsonPath, claudeJsonBefore);
    writeFileSync(skillPath, skillBefore);

    // Run real install.sh (piped, non-interactive) against loopback R2.
    const installed = await runPty(["bash", "-c", 'cat "$1" | bash', "bash", r2.installerCopy], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.latestUrl }),
      timeoutMs: 90_000,
    });
    expect(installed.code, installed.text).toBe(0);
    expect(installed.text).toContain("claude-splice is installed");
    expect(installed.text).toContain("existing settings, MCPs, skills, and projects");
    expect(installed.text).toContain("default claude");

    // Verify claude-splice symlink landed and plain claude / ~/.claude stayed untouched.
    const cliLink = join(sb.box.bin, "claude-splice");
    expect(lstatSync(cliLink).isSymbolicLink()).toBe(true);
    expect(readlinkSync(cliLink)).toBe(join(sb.box.share, "splice-launch"));
    expect((statSync(cliLink).mode & 0o111) !== 0).toBe(true);
    expect(existsSync(join(sb.box.bin, "claude"))).toBe(false);
    expect(readFileSync(join(sb.tools, "claude"), "utf8")).toBe(claudeStubBefore);
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);
    expect(readFileSync(claudeJsonPath, "utf8")).toBe(claudeJsonBefore);
    expect(readFileSync(skillPath, "utf8")).toBe(skillBefore);
    expect(existsSync(join(claudeDir, "commands", "login.md"))).toBe(false);

    // Seed a minimal provider and run non-interactive splice setup + status + doctor.
    sb.seedMinimalProviderTopology();
    const setup = await runQuiet([join(sb.box.bin, "splice"), "setup"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_OR_KEY: "test-key" }),
      timeoutMs: 45_000,
    });
    expect(setup.code, setup.text).toBe(0);
    expect(setup.text).toContain("claude-splice");

    const status = await runQuiet([join(sb.box.bin, "splice"), "status"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_OR_KEY: "test-key" }),
    });
    expect(status.code, status.text).toBe(0);
    expect(status.text).toContain("`claude-splice`");

    const doctor = await runQuiet([join(sb.box.bin, "splice"), "doctor"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_OR_KEY: "test-key" }),
    });
    expect(doctor.text).toContain("claude-splice");
    expect(doctor.text).toContain("claude on PATH stays untouched");
    expect(doctor.text).not.toContain("'claude-splice' →");

    // Start the real daemon and launch through `~/.local/bin/claude-splice`.
    await sb.startDaemon();
    const launched = await runQuiet([cliLink, "-p", "hello from fresh e2e"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_OR_KEY: "test-key", MY_USER_VAR: "keep-me" }),
    });
    expect(launched.code, launched.text).toBe(0);
    expect(existsSync(captureFile), `claude stub was not invoked:\n${launched.text}`).toBe(true);

    const captured = JSON.parse(readFileSync(captureFile, "utf8")) as {
      argv: string[];
      env: Record<string, string | null>;
      overlay: Record<string, unknown> | null;
      userFiles: {
        settings: {
          theme?: string;
          permissions?: { allow?: string[] };
          env?: Record<string, string>;
          hooks?: { PreToolUse?: unknown[] };
        } | null;
        claudeJson: {
          mcpServers?: Record<string, unknown>;
          projects?: Record<string, { hasTrustDialogAccepted?: boolean }>;
        } | null;
        skill: string | null;
      };
    };

    // Door routing & gateway auth without CLAUDE_CONFIG_DIR override.
    expect(captured.env.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sb.controlPort}/door`);
    expect(captured.env.ANTHROPIC_AUTH_TOKEN?.length ?? 0).toBeGreaterThan(10);
    expect(captured.env.CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY).toBe("1");
    expect(captured.env.CLAUDE_CONFIG_DIR ?? "").toBe("");
    expect(captured.env.MY_USER_VAR).toBe("keep-me");
    expect(captured.argv).toContain("-p");
    expect(captured.argv).toContain("hello from fresh e2e");
    expect(captured.argv).not.toContain("--strict-mcp-config");
    expect(captured.argv).not.toContain("--setting-sources");

    // Overlay never shadows user settings, user MCPs, permissions, themes, plugins, or user hooks.
    expect(captured.overlay).not.toBeNull();
    expect(captured.overlay?.permissions).toBeUndefined();
    expect(captured.overlay?.mcpServers).toBeUndefined();
    expect(captured.overlay?.enabledPlugins).toBeUndefined();
    expect(captured.overlay?.disabledPlugins).toBeUndefined();
    expect(captured.overlay?.theme).toBeUndefined();
    const overlayEnv = captured.overlay?.env as Record<string, string> | undefined;
    expect(overlayEnv?.MY_USER_VAR).toBeUndefined();
    expect(overlayEnv?.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sb.controlPort}/door`);

    // All user settings, hooks, MCPs, projects, and skills remain readable inside claude-splice.
    expect(captured.userFiles.settings?.theme).toBe("dark");
    expect(captured.userFiles.settings?.permissions?.allow).toEqual(["Bash(git status)"]);
    expect(captured.userFiles.settings?.hooks?.PreToolUse?.length).toBe(1);
    expect(captured.userFiles.claudeJson?.mcpServers?.["my-user-mcp"]).toBeDefined();
    expect(captured.userFiles.claudeJson?.projects?.["/work/demo"]?.hasTrustDialogAccepted).toBe(true);
    expect(captured.userFiles.skill).toBe(skillBefore);

    // Zero mutation of ~/.claude, ~/.claude.json, skills, or plain claude.
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);
    expect(readFileSync(claudeJsonPath, "utf8")).toBe(claudeJsonBefore);
    expect(readFileSync(skillPath, "utf8")).toBe(skillBefore);
    expect(existsSync(join(claudeDir, "commands", "login.md"))).toBe(false);
    expect(readFileSync(join(sb.tools, "claude"), "utf8")).toBe(claudeStubBefore);

    // Interactive `splice upgrade --aftercare` prints the clear claude-splice summary too.
    const aftercare = await runQuiet([join(sb.box.bin, "splice"), "upgrade", "--aftercare"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_OR_KEY: "test-key" }),
    });
    expect(aftercare.code, aftercare.text).toBe(0);
    expect(aftercare.text).toContain("claude-splice is installed");
    expect(aftercare.text).toContain("existing settings, MCPs, skills, and projects");

    // `splice uninstall --all` removes claude-splice and splice cleanly while preserving user files.
    await sb.stopDaemon();
    const uninstalled = await runQuiet([join(sb.box.bin, "splice"), "uninstall", "--all"], {
      cwd: sb.box.work,
      env: sb.env(),
    });
    expect(uninstalled.code, uninstalled.text).toBe(0);
    expect(existsSync(cliLink)).toBe(false);
    expect(existsSync(join(sb.box.bin, "splice"))).toBe(false);
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);
    expect(readFileSync(claudeJsonPath, "utf8")).toBe(claudeJsonBefore);
    expect(readFileSync(skillPath, "utf8")).toBe(skillBefore);
    expect(readFileSync(join(sb.tools, "claude"), "utf8")).toBe(claudeStubBefore);
  }, 120_000);

  test("2. stale Desktop artifacts (hybridPointer, splice-side-by-side.json, SIDE_BY_SIDE) -> offer-desktop offers upgrade and desktop on heals to UUID app mode", async () => {
    const sb = newSandbox();
    sb.installStubDesktopBinary();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    seedSeatd(sb);

    // Seed stale SIDE_BY_SIDE state + legacy splice-side-by-side.json + stale hybridPointer.
    writeFileSync(join(sb.state, "desktop.json"), '{"on":true}\n');
    const besideDir = besideLibraryDir(sb);
    mkdirSync(besideDir, { recursive: true });
    writeFileSync(
      join(besideDir, "_meta.json"),
      JSON.stringify({
        appliedId: "splice-side-by-side",
        entries: [{ id: "splice-side-by-side", name: "Splice" }],
      }),
    );
    writeFileSync(join(besideDir, "splice-side-by-side.json"), '{"deploymentMode":"3p"}\n');

    mkdirSync(sb.desktopLibraryDir, { recursive: true });
    writeFileSync(
      join(sb.desktopLibraryDir, "_meta.json"),
      JSON.stringify({
        appliedId: null,
        hybridPointer: { mode: "legacy" },
        entries: [{ id: "splice-side-by-side", name: "Splice" }],
      }),
    );
    writeFileSync(join(sb.desktopLibraryDir, "splice-side-by-side.json"), '{"deploymentMode":"3p"}\n');

    const isolatedMacApps = join(sb.box.dir, "Applications");
    mkdirSync(isolatedMacApps, { recursive: true });
    const runEnv = sb.env({
      E2E_OR_KEY: "test-key",
      SPLICE_MAC_APPLICATIONS_DIR: isolatedMacApps,
    });

    // `offer-desktop --show` must offer enabling Desktop (not suppressed by stale SIDE_BY_SIDE).
    const offer = await runQuiet([join(sb.box.bin, "splice"), "offer-desktop", "--show"], {
      cwd: sb.box.work,
      env: runEnv,
    });
    expect(offer.code, offer.text).toBe(0);
    expect(offer.text).toContain("Claude Desktop detected");
    expect(offer.text).toContain("splice desktop on");

    // Start the real daemon and run `splice desktop on --yes`.
    await sb.startDaemon();
    const enabled = await runQuiet([join(sb.box.bin, "splice"), "desktop", "on", "--yes"], {
      cwd: sb.box.work,
      env: runEnv,
    });
    expect(enabled.code, enabled.text).toBe(0);

    // Verify desktop.json healed to app mode with a UUID app_id.
    const desktopRecord = JSON.parse(readFileSync(join(sb.state, "desktop.json"), "utf8")) as {
      on?: boolean;
      app_id?: string;
      app_library?: unknown;
    };
    expect(desktopRecord.on).toBe(true);
    expect(desktopRecord.app_id).toMatch(UUID_RE);
    expect(desktopRecord.app_library).toBeTruthy();

    // Verify _meta.json has UUID appliedId and NO hybridPointer, and beside legacy splice-side-by-side.json was retired.
    const meta = JSON.parse(readFileSync(join(sb.desktopLibraryDir, "_meta.json"), "utf8")) as {
      appliedId?: string;
      hybridPointer?: unknown;
      entries?: Array<{ id: string; name: string }>;
    };
    expect(meta.appliedId).toBe(desktopRecord.app_id);
    expect(meta.hybridPointer).toBeUndefined();
    expect(existsSync(join(besideDir, "splice-side-by-side.json"))).toBe(false);
    const besideMetaPath = join(besideDir, "_meta.json");
    if (existsSync(besideMetaPath)) {
      const besideMeta = JSON.parse(readFileSync(besideMetaPath, "utf8")) as {
        entries?: Array<{ id: string; name: string }>;
      };
      expect(besideMeta.entries?.some((e) => e.id === "splice-side-by-side")).toBe(false);
    }

    // Verify applied UUID config has deploymentMode: "3p", disableDeploymentModeChooser: true,
    // and an executable desktop-credential script returning the exact desktop key.
    const appliedConfig = JSON.parse(
      readFileSync(join(sb.desktopLibraryDir, `${meta.appliedId}.json`), "utf8"),
    ) as {
      deploymentMode?: string;
      disableDeploymentModeChooser?: boolean;
      inferenceCredentialHelper?: string;
    };
    expect(appliedConfig.deploymentMode).toBe("3p");
    expect(appliedConfig.disableDeploymentModeChooser).toBe(true);
    const credHelper = appliedConfig.inferenceCredentialHelper ?? "";
    expect(credHelper.length).toBeGreaterThan(0);
    expect(existsSync(credHelper), `missing credential helper ${credHelper}`).toBe(true);
    expect((statSync(credHelper).mode & 0o111) !== 0).toBe(true);

    const credRun = Bun.spawnSync([credHelper], {
      cwd: sb.box.work,
      env: { ...Bun.env, ...runEnv },
      stdout: "pipe",
      stderr: "pipe",
    });
    expect(credRun.exitCode, credRun.stderr.toString()).toBe(0);
    const expectedKey = readFileSync(join(sb.state, "desktop-key"), "utf8").trim();
    expect(credRun.stdout.toString().trim()).toBe(expectedKey);
  }, 120_000);

  test.skipIf(process.platform !== "darwin")(
    "3. macOS Applications launcher journey: installs in Applications root, migrates ~/Applications, runs under LaunchServices PATH, uninstalls cleanly",
    async () => {
      const sb = newSandbox();
      sb.installStubDesktopBinary();
      sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
      sb.seedMinimalProviderTopology();
      seedSeatd(sb);

      const isolatedApps = join(sb.box.dir, "Applications");
      mkdirSync(isolatedApps, { recursive: true });
      const realAppsHadSplice = existsSync("/Applications/Claude (Splice).app");

      // Pre-seed a legacy Splice-managed ~/Applications/Claude (Splice).app bundle.
      const legacyBundle = join(sb.box.home, "Applications", "Claude (Splice).app");
      mkdirSync(join(legacyBundle, "Contents", "MacOS"), { recursive: true });
      writeFileSync(join(legacyBundle, "Contents", ".splice-managed"), "legacy\n");
      writeFileSync(join(legacyBundle, "Contents", "MacOS", "claude-splice"), "#!/bin/sh\nexit 0\n");

      const runEnv = sb.env({
        E2E_OR_KEY: "test-key",
        SPLICE_MAC_APPLICATIONS_DIR: isolatedApps,
      });

      await sb.startDaemon();
      const enabled = await runQuiet([join(sb.box.bin, "splice"), "desktop", "on", "--yes"], {
        cwd: sb.box.work,
        env: runEnv,
      });
      expect(enabled.code, enabled.text).toBe(0);

      // Bundle installed in isolated Applications root and legacy ~/Applications copy migrated away.
      const installedBundle = join(isolatedApps, "Claude (Splice).app");
      const launcherExe = join(installedBundle, "Contents", "MacOS", "claude-splice");
      expect(existsSync(join(installedBundle, "Contents", ".splice-managed"))).toBe(true);
      expect(existsSync(launcherExe)).toBe(true);
      expect((statSync(launcherExe).mode & 0o111) !== 0).toBe(true);
      expect(existsSync(legacyBundle)).toBe(false);

      // Run the generated launcher under LaunchServices minimal PATH=/usr/bin:/bin:/usr/sbin:/sbin.
      const minimalEnv: Record<string, string> = {
        HOME: sb.box.home,
        PATH: "/usr/bin:/bin:/usr/sbin:/sbin",
        XDG_CONFIG_HOME: sb.configHome,
        SPLICE_SHARE_DIR: sb.box.share,
        SPLICE_BIN_DIR: sb.box.bin,
        SPLICE_JAVA: "",
        SPLICE_JAR: "",
        SPLICE_STATE_DIR: sb.state,
        SPLICE_CONTROL_PORT: String(sb.controlPort),
        SPLICE_MAC_APPLICATIONS_DIR: isolatedApps,
        E2E_OR_KEY: "test-key",
        JAVA_TOOL_OPTIONS: runEnv.JAVA_TOOL_OPTIONS ?? "",
      };
      const launched = await runQuiet([launcherExe], {
        cwd: sb.box.work,
        env: minimalEnv,
        timeoutMs: 45_000,
      });
      expect(launched.code, launched.text).toBe(0);
      expect(existsSync(sb.desktopLaunchLog), `stub Claude.app was not launched:\n${launched.text}`).toBe(true);
      expect(readFileSync(sb.desktopLaunchLog, "utf8")).toContain("--user-data-dir=");

      // `splice uninstall --all` removes the isolated Applications bundle and never touches real /Applications.
      await sb.stopDaemon();
      const uninstalled = await runQuiet([join(sb.box.bin, "splice"), "uninstall", "--all"], {
        cwd: sb.box.work,
        env: runEnv,
      });
      expect(uninstalled.code, uninstalled.text).toBe(0);
      expect(existsSync(installedBundle)).toBe(false);
      expect(existsSync("/Applications/Claude (Splice).app")).toBe(realAppsHadSplice);
    },
    120_000,
  );

  test("4. deprecated legacy head commands (claudex, claude-grok) keep working on both 0.7+ providers-only and 0.6.x [heads.*] configs with deprecation warnings and no raw JSON errors", async () => {
    // 4a. 0.7+ providers-only topology (no [heads.*]) with leftover ~/.local/bin/claudex & claude-grok symlinks.
    const sbProvidersOnly = newSandbox();
    const captureProvidersOnly = join(sbProvidersOnly.box.dir, "legacy-providers-only-capture.json");
    writeCapturingClaudeStub(sbProvidersOnly, captureProvidersOnly);
    sbProvidersOnly.seedInstalled(artifacts.jarPath, artifacts.shimFile);

    const claudeDir = join(sbProvidersOnly.box.home, ".claude");
    mkdirSync(claudeDir, { recursive: true });
    const settingsPath = join(claudeDir, "settings.json");
    const settingsBefore = '{"theme":"light"}\n';
    writeFileSync(settingsPath, settingsBefore);

    writeFileSync(
      sbProvidersOnly.configFile,
      [
        "[daemon]",
        `control_port = ${sbProvidersOnly.controlPort}`,
        "auto_update = false",
        "",
        "[providers.codex]",
        'dialect = "openai-responses"',
        'base_url = "http://127.0.0.1:1"',
        'auth = { kind = "api-key", env = "E2E_MOCK_KEY" }',
        'pinned_model = "gpt-6-sol"',
        "[[providers.codex.models]]",
        'id = "gpt-6-sol"',
        "context_window = 272000",
        "",
        "[providers.grok]",
        'dialect = "openai-responses"',
        'base_url = "http://127.0.0.1:1"',
        'auth = { kind = "api-key", env = "E2E_MOCK_KEY" }',
        'pinned_model = "grok-4.7"',
        "[[providers.grok.models]]",
        'id = "grok-4.7"',
        "context_window = 500000",
        "",
      ].join("\n"),
    );

    const shimDst = join(sbProvidersOnly.box.share, "splice-launch");
    const claudexLink = join(sbProvidersOnly.box.bin, "claudex");
    const grokLink = join(sbProvidersOnly.box.bin, "claude-grok");
    const bogusLink = join(sbProvidersOnly.box.bin, "claude-nonexistent-xyz");
    symlinkSync(shimDst, claudexLink);
    symlinkSync(shimDst, grokLink);
    symlinkSync(shimDst, bogusLink);

    const envProvidersOnly = sbProvidersOnly.env({ E2E_CODEX_KEY: "codex-key", E2E_GROK_KEY: "grok-key" });
    await sbProvidersOnly.startDaemon();

    const claudexRun = await runQuiet([claudexLink, "-p", "legacy codex"], {
      cwd: sbProvidersOnly.box.work,
      env: envProvidersOnly,
    });
    expect(claudexRun.code, claudexRun.text).toBe(0);
    expect(claudexRun.text).toContain("claudex is deprecated; running via claude-splice");
    expect(claudexRun.text).toContain("Switch to claude-splice");
    const codexCaptured = JSON.parse(readFileSync(captureProvidersOnly, "utf8")) as {
      env: Record<string, string | null>;
    };
    expect(codexCaptured.env.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sbProvidersOnly.controlPort}/door`);
    expect(codexCaptured.env.ANTHROPIC_MODEL).toContain("6-sol");
    expect(codexCaptured.env.CLAUDE_CONFIG_DIR ?? "").toBe("");

    rmSync(captureProvidersOnly, { force: true });
    const grokRun = await runQuiet([grokLink, "-p", "legacy grok"], {
      cwd: sbProvidersOnly.box.work,
      env: envProvidersOnly,
    });
    expect(grokRun.code, grokRun.text).toBe(0);
    expect(grokRun.text).toContain("claude-grok is deprecated; running via claude-splice");
    const grokCaptured = JSON.parse(readFileSync(captureProvidersOnly, "utf8")) as {
      env: Record<string, string | null>;
    };
    expect(grokCaptured.env.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sbProvidersOnly.controlPort}/door`);
    expect(grokCaptured.env.ANTHROPIC_MODEL).toContain("4.7");
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);

    // Truly unknown command prints a plain actionable error (no raw JSON blob).
    const bogusRun = await runQuiet([bogusLink, "-p", "bogus"], {
      cwd: sbProvidersOnly.box.work,
      env: envProvidersOnly,
    });
    expect(bogusRun.code).not.toBe(0);
    expect(bogusRun.text).toContain("no launchable head named 'claude-nonexistent-xyz'");
    expect(bogusRun.text).toContain("claude-splice");
    expect(bogusRun.text).not.toContain('{"error"');

    await sbProvidersOnly.stopDaemon();

    // 4b. 0.6.x-style [heads.*] topology still launches cleanly on the gateway with deprecation notice pointing to claude-splice.
    const sbWithHeads = newSandbox();
    const captureWithHeads = join(sbWithHeads.box.dir, "legacy-heads-capture.json");
    writeCapturingClaudeStub(sbWithHeads, captureWithHeads);
    sbWithHeads.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sbWithHeads.seedMultiHead064Topology();

    const envWithHeads = sbWithHeads.env({ E2E_CODEX_KEY: "codex-key", E2E_GROK_KEY: "grok-key" });
    const linked = await runQuiet([join(sbWithHeads.box.bin, "splice"), "install", "--all"], {
      cwd: sbWithHeads.box.work,
      env: envWithHeads,
    });
    expect(linked.code, linked.text).toBe(0);

    await sbWithHeads.startDaemon();
    const legacyHeadRun = await runQuiet([join(sbWithHeads.box.bin, "claudex"), "-p", "legacy head turn"], {
      cwd: sbWithHeads.box.work,
      env: envWithHeads,
    });
    expect(legacyHeadRun.code, legacyHeadRun.text).toBe(0);
    expect(legacyHeadRun.text).toContain("custom heads are deprecated");
    expect(legacyHeadRun.text).toContain("claude-splice");
    const headCaptured = JSON.parse(readFileSync(captureWithHeads, "utf8")) as {
      env: Record<string, string | null>;
    };
    expect(headCaptured.env.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sbWithHeads.controlPort}/door`);
    await sbWithHeads.stopDaemon();
  }, 120_000);
});
