// Fresh-user end-to-end journeys over the real install.sh, packaged splice.jar, splice-launch shim,
// and live daemon across Linux and macOS (`ci/verify (packaged)` + `ci/macos`):
// 1. Clean 0.7+ install -> `claude-splice` launches on the Splice door without shadowing user
//    settings, hooks, MCPs, projects, or personal skills, leaving default `claude`,
//    `~/.claude/settings.json`, `~/.claude.json`, and personal skills untouched (managing only
//    Splice's own `~/.claude/skills/splice` plugin subtree, which uninstall removes).
// 2. Stale Desktop artifacts (`hybridPointer`, `splice-side-by-side.json`, `SIDE_BY_SIDE` state) ->
//    `offer-desktop` offers upgrading, `splice desktop on` migrates legacy on-door side-by-side
//    profiles and heals primary to UUID `mode: app`, and `splice desktop off` restores `_meta.json`
//    byte-for-byte including `appliedId: null` and `hybridPointer`.
// 3. macOS Applications launcher journey (`ci/macos` / darwin): installs an account-neutral
//    `Claude (Splice).app` in the isolated Applications root, migrates legacy `~/Applications`,
//    launches cleanly under LaunchServices minimal `PATH`, and removes cleanly on `splice uninstall`.
// 4. Deprecated legacy head commands (`claudex`, `claude-grok`, `claudefw`) keep working on both
//    0.7+ providers-only and 0.6.x `[heads.*]` configs with deprecation warnings and plain errors.
import { afterAll, afterEach, beforeAll, describe, expect, test } from "bun:test";
import {
  chmodSync,
  cpSync,
  existsSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  readlinkSync,
  rmSync,
  statSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { isErrno } from "../../gate/src/lib/handled-error.ts";
import { RIGS } from "../src/commands/conformance.ts";
import { journey } from "../src/matrix/journey-results.ts";
import { codexProfile, desktopProfiles } from "./profile-journeys.ts";
import {
  createEnvSandbox,
  packagedArtifacts,
  runPty,
  runQuiet,
  sanitizedHostEnv,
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

function assertAbsentNoFollow(path: string): void {
  let present = false;
  try {
    lstatSync(path);
    present = true;
  } catch (err) {
    if (!isErrno(err, "ENOENT")) throw err;
    present = false;
  }
  expect(present, `expected entry to be absent (including dangling symlinks): ${path}`).toBe(false);
}

function writeCapturingClaudeStub(sb: EnvSandbox, captureFile: string): string {
  const claudeBin = join(sb.tools, "claude");
  const script = [
    "#!/usr/bin/env bun",
    'import { existsSync, readFileSync, writeFileSync } from "node:fs";',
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
    "const payload = {",
    "  argv: args,",
    "  env: {",
    "    ANTHROPIC_BASE_URL: process.env.ANTHROPIC_BASE_URL ?? null,",
    "    ANTHROPIC_AUTH_TOKEN: process.env.ANTHROPIC_AUTH_TOKEN ?? null,",
    "    ANTHROPIC_MODEL: process.env.ANTHROPIC_MODEL ?? null,",
    "    CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: process.env.CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY ?? null,",
    "    CLAUDE_CONFIG_DIR: process.env.CLAUDE_CONFIG_DIR ?? null,",
    "    DISABLE_LOGIN_COMMAND: process.env.DISABLE_LOGIN_COMMAND ?? null,",
    "  },",
    "  overlay,",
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
  test("H5a. publish, sync, relaunch and undo in the isolated Desktop profile", () =>
    journey("H5a", "packaged", async () => {
      const sb = newSandbox();
      sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
      seedSeatd(sb);
      await desktopProfiles(sb);
    }), 120_000);

  for (const selection of ["blank", "explicit"] as const) {
    test(`H5a. Codex peer attaches under the ${selection} home selection`, () =>
      journey(`H5a.codex-${selection}`, "packaged", async () => {
        const sb = newSandbox();
        sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
        sb.seedMinimalProviderTopology();
        await codexProfile(sb, selection);
      }), 60_000);
  }

  test("1. clean install -> claude-splice reaches door with unshadowed launch args/overlay while user files and default claude stay untouched", async () => {
    const sb = newSandbox();
    const captureFile = join(sb.box.dir, "claude-capture.json");
    const claudeStubBefore = writeCapturingClaudeStub(sb, captureFile);

    // Pre-seed rich user Claude Code state (settings, user hooks, user MCPs + projects, personal skill).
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

    // Run real install.sh (piped, non-interactive) against loopback R2 with strict allowlisted env.
    const installed = await runPty(["bash", "-c", 'cat "$1" | bash', "bash", r2.installerCopy], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.latestUrl }),
      timeoutMs: 90_000,
    });
    expect(installed.code, installed.text).toBe(0);
    expect(installed.text).toContain("claude-splice is installed");
    expect(installed.text).toContain("existing settings, MCPs, skills, and projects");
    expect(installed.text).toContain("default claude");

    // Verify claude-splice symlink landed, user files stayed byte-for-byte untouched, and the ONLY
    // entry install.sh added under ~/.claude is Splice's own managed ~/.claude/skills/splice plugin subtree.
    const cliLink = join(sb.box.bin, "claude-splice");
    expect(lstatSync(cliLink).isSymbolicLink()).toBe(true);
    expect(readlinkSync(cliLink)).toBe(join(sb.box.share, "splice-launch"));
    expect((statSync(cliLink).mode & 0o111) !== 0).toBe(true);
    assertAbsentNoFollow(join(sb.box.bin, "claude"));
    expect(readFileSync(join(sb.tools, "claude"), "utf8")).toBe(claudeStubBefore);
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);
    expect(readFileSync(claudeJsonPath, "utf8")).toBe(claudeJsonBefore);
    expect(readFileSync(skillPath, "utf8")).toBe(skillBefore);
    assertAbsentNoFollow(join(claudeDir, "commands", "login.md"));
    expect(readdirSync(claudeDir).sort()).toEqual(["settings.json", "skills"]);
    expect(readdirSync(join(claudeDir, "skills")).sort()).toEqual(["my-custom-skill", "splice"]);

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
    await sb.startDaemon({ E2E_OR_KEY: "test-key" });
    const launched = await runQuiet([cliLink, "-p", "hello from fresh e2e"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_OR_KEY: "test-key" }),
    });
    expect(launched.code, launched.text).toBe(0);
    expect(existsSync(captureFile), `claude stub was not invoked:\n${launched.text}`).toBe(true);

    const captured = JSON.parse(readFileSync(captureFile, "utf8")) as {
      argv: string[];
      env: Record<string, string | null>;
      overlay: Record<string, unknown> | null;
    };

    // Door routing & gateway auth without CLAUDE_CONFIG_DIR override or setting-source restrictions.
    expect(captured.env.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sb.controlPort}/door`);
    expect(captured.env.ANTHROPIC_AUTH_TOKEN?.length ?? 0).toBeGreaterThan(10);
    expect(captured.env.CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY).toBe("1");
    expect(captured.env.CLAUDE_CONFIG_DIR ?? "").toBe("");
    expect(captured.argv).toContain("-p");
    expect(captured.argv).toContain("hello from fresh e2e");
    expect(captured.argv).not.toContain("--strict-mcp-config");
    expect(captured.argv).not.toContain("--setting-sources");

    // Overlay never shadows user settings, user MCPs, permissions, themes, plugins, or user PreToolUse hooks.
    expect(captured.overlay).not.toBeNull();
    expect(captured.overlay?.permissions).toBeUndefined();
    expect(captured.overlay?.mcpServers).toBeUndefined();
    expect(captured.overlay?.enabledPlugins).toBeUndefined();
    expect(captured.overlay?.disabledPlugins).toBeUndefined();
    expect(captured.overlay?.theme).toBeUndefined();
    const overlayHooks = captured.overlay?.hooks as Record<string, unknown> | undefined;
    expect(overlayHooks?.PreToolUse).toBeUndefined();
    const overlayEnv = captured.overlay?.env as Record<string, string> | undefined;
    expect(overlayEnv?.MY_USER_VAR).toBeUndefined();
    expect(overlayEnv?.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sb.controlPort}/door`);

    // Launch itself performs zero mutation on user settings, .claude.json, personal skills, login.md, or default claude.
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);
    expect(readFileSync(claudeJsonPath, "utf8")).toBe(claudeJsonBefore);
    expect(readFileSync(skillPath, "utf8")).toBe(skillBefore);
    assertAbsentNoFollow(join(claudeDir, "commands", "login.md"));
    expect(readFileSync(join(sb.tools, "claude"), "utf8")).toBe(claudeStubBefore);

    // Interactive `splice upgrade --aftercare` prints the clear claude-splice summary too.
    const aftercare = await runQuiet([join(sb.box.bin, "splice"), "upgrade", "--aftercare"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_OR_KEY: "test-key" }),
    });
    expect(aftercare.code, aftercare.text).toBe(0);
    expect(aftercare.text).toContain("claude-splice is installed");
    expect(aftercare.text).toContain("existing settings, MCPs, skills, and projects");

    // `splice uninstall --all` removes claude-splice, splice, and managed ~/.claude/skills/splice cleanly
    // while preserving user settings, .claude.json, personal skills, and default claude.
    await sb.stopDaemon();
    const uninstalled = await runQuiet([join(sb.box.bin, "splice"), "uninstall", "--all"], {
      cwd: sb.box.work,
      env: sb.env(),
    });
    expect(uninstalled.code, uninstalled.text).toBe(0);
    assertAbsentNoFollow(cliLink);
    assertAbsentNoFollow(join(sb.box.bin, "splice"));
    assertAbsentNoFollow(join(claudeDir, "skills", "splice"));
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);
    expect(readFileSync(claudeJsonPath, "utf8")).toBe(claudeJsonBefore);
    expect(readFileSync(skillPath, "utf8")).toBe(skillBefore);
    expect(readFileSync(join(sb.tools, "claude"), "utf8")).toBe(claudeStubBefore);
  }, 120_000);

  test("2. H5a: migrate a stale Desktop, change models, undo --replace-default byte-for-byte and refuse managed profiles", async () => {
    const sb = newSandbox();
    sb.installStubDesktopBinary();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    seedSeatd(sb);
    const chat = RIGS["openai-chat"]!;
    using upstream = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        if (req.method !== "POST" || !new URL(req.url).pathname.endsWith(chat.suffix) ||
            (await req.json() as { model?: string }).model !== "second-chat") {
          return new Response(null, { status: 404 });
        }
        return new Response(chat.stream, { headers: { "content-type": "text/event-stream" } });
      },
    });
    const topology = sb.seedMinimalProviderTopology().replace("http://127.0.0.1:1", upstream.url.origin);
    writeFileSync(sb.configFile, topology + `
[[providers.mockchat.models]]
id = "second-chat"
label = "Second Chat"
context_window = 128000
`);

    const doorUrl = `http://127.0.0.1:${sb.controlPort}/door`;

    // Seed off state + genuine on-door legacy splice-side-by-side.json + primary hybridPointer.
    writeFileSync(join(sb.state, "desktop.json"), '{"on":false}\n');
    const besideDir = besideLibraryDir(sb);
    mkdirSync(besideDir, { recursive: true });
    writeFileSync(
      join(besideDir, "_meta.json"),
      JSON.stringify({
        appliedId: "splice-side-by-side",
        entries: [{ id: "splice-side-by-side", name: "Splice" }],
      }),
    );
    writeFileSync(
      join(besideDir, "splice-side-by-side.json"),
      JSON.stringify({
        deploymentMode: "3p",
        inferenceProvider: "gateway",
        inferenceGatewayBaseUrl: doorUrl,
      }) + "\n",
    );

    // A real, applied 3P configuration next door is discoverable, but belongs to another gateway.
    const sibling = join(dirname(dirname(sb.desktopLibraryDir)), "other-app", "Claude-3p", "configLibrary");
    const otherId = crypto.randomUUID();
    const otherConfig = '{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"http://127.0.0.1:1/door"}\n';
    const personal = { id: otherId, name: "Personal" };
    const siblingMeta = JSON.stringify({ appliedId: otherId, entries: [personal] }) + "\n";
    for (const library of [sb.desktopLibraryDir, sibling]) {
      mkdirSync(library, { recursive: true });
      writeFileSync(join(library, otherId + ".json"), otherConfig);
    }
    writeFileSync(join(sibling, "_meta.json"), siblingMeta);
    const terminalKey = crypto.randomUUID();
    writeFileSync(join(sb.state, "terminal-key"), terminalKey, { mode: 0o600 });
    function checkPersonalFiles() {
      expect(readFileSync(join(sb.state, "terminal-key"), "utf8") === terminalKey).toBe(true);
      expect(readFileSync(join(sibling, "_meta.json"), "utf8")).toBe(siblingMeta);
      expect(readdirSync(sibling).sort()).toEqual(["_meta.json", otherId + ".json"].sort());
      for (const library of [sb.desktopLibraryDir, sibling]) {
        expect(readFileSync(join(library, otherId + ".json"), "utf8")).toBe(otherConfig);
      }
    }
    const primaryMetaBefore = JSON.stringify(
      {
        appliedId: null,
        hybridPointer: { mode: "legacy" },
        entries: [personal],
      },
      null,
      2,
    ) + "\n";
    writeFileSync(join(sb.desktopLibraryDir, "_meta.json"), primaryMetaBefore);

    const runEnv = sb.env({ E2E_OR_KEY: "test-key" });

    // `offer-desktop --show` offers enabling Claude (Splice) gateway mode when Desktop is off.
    const offer = await runQuiet([join(sb.box.bin, "splice"), "offer-desktop", "--show"], {
      cwd: sb.box.work,
      env: runEnv,
    });
    expect(offer.code, offer.text).toBe(0);
    expect(offer.text).toContain("Claude Desktop detected");
    expect(offer.text).toContain("splice desktop on");

    // Start the real daemon and run default `splice desktop on --yes`.
    await sb.startDaemon({ E2E_OR_KEY: "test-key" });
    const enabled = await runQuiet([join(sb.box.bin, "splice"), "desktop", "on", "--yes"], {
      cwd: sb.box.work,
      env: runEnv,
    });
    expect(enabled.code, enabled.text).toBe(0);
    expect(enabled.text).toContain("Claude (Splice) gateway mode is on");

    // Primary `_meta.json` MUST stay 100% untouched by default `splice desktop on`!
    expect(readFileSync(join(sb.desktopLibraryDir, "_meta.json"), "utf8")).toBe(primaryMetaBefore);

    // Once isolated `Claude (Splice)` gateway mode is active, `offer-desktop --show` treats it as already enabled.
    const offerAfter = await runQuiet([join(sb.box.bin, "splice"), "offer-desktop", "--show"], {
      cwd: sb.box.work,
      env: runEnv,
    });
    expect(offerAfter.code, offerAfter.text).toBe(0);
    expect(offerAfter.text).not.toContain("Claude Desktop detected");
    expect(offerAfter.text).not.toContain("splice desktop on");

    // Verify beside profile was MIGRATED to valid UUID pointing at `door` with `inferenceModels`, `3p`, and helper.
    assertAbsentNoFollow(join(besideDir, "splice-side-by-side.json"));
    const besideMetaPath = join(besideDir, "_meta.json");
    expect(existsSync(besideMetaPath)).toBe(true);
    const besideMeta = JSON.parse(readFileSync(besideMetaPath, "utf8")) as {
      appliedId?: string;
      entries?: Array<{ id: string; name: string }>;
    };
    expect(besideMeta.appliedId).toMatch(UUID_RE);
    expect(besideMeta.entries?.some((e) => e.id === "splice-side-by-side")).toBe(false);
    expect(besideMeta.entries?.some((e) => e.id === besideMeta.appliedId)).toBe(true);
    const besideConfigPath = join(besideDir, `${besideMeta.appliedId}.json`);
    expect(existsSync(besideConfigPath)).toBe(true);
    const besideConfig = JSON.parse(readFileSync(besideConfigPath, "utf8")) as {
      inferenceGatewayBaseUrl?: string;
      deploymentMode?: string;
      disableDeploymentModeChooser?: boolean;
      inferenceCredentialHelper?: string;
      inferenceModels?: Array<{ name: string }>;
    };
    expect(besideConfig.inferenceGatewayBaseUrl).toBe(doorUrl);
    expect(besideConfig.deploymentMode).toBe("3p");
    expect(besideConfig.disableDeploymentModeChooser).toBe(true);
    expect(besideConfig.inferenceModels?.[0]?.name).toBe("claude-mockchat--mock-chat");

    const credHelper = besideConfig.inferenceCredentialHelper ?? "";
    expect(credHelper.length).toBeGreaterThan(0);
    expect(existsSync(credHelper), `missing credential helper ${credHelper}`).toBe(true);
    expect((statSync(credHelper).mode & 0o111) !== 0).toBe(true);

    const credRun = Bun.spawnSync([credHelper], {
      cwd: sb.box.work,
      env: runEnv,
      stdout: "pipe",
      stderr: "pipe",
    });
    expect(credRun.exitCode, credRun.stderr.toString()).toBe(0);
    const expectedKey = readFileSync(join(sb.state, "desktop-key"), "utf8").trim();
    const credential = credRun.stdout.toString().trim();
    expect(credential.length > 0 && credential === expectedKey).toBe(true);
    checkPersonalFiles();

    // Explicit opt-in `--replace-default` applies to primary `_meta.json`, and `splice desktop off` restores it byte-for-byte.
    const replaced = await runQuiet(
      [join(sb.box.bin, "splice"), "desktop", "on", "--model", "claude-mockchat--second-chat", "--replace-default", "--yes"],
      { cwd: sb.box.work, env: runEnv },
    );
    expect(replaced.code, replaced.text).toBe(0);
    const desktopRecord = JSON.parse(readFileSync(join(sb.state, "desktop.json"), "utf8")) as {
      on?: boolean;
      app_id?: string;
    };
    expect(desktopRecord.on).toBe(true);
    expect(desktopRecord.app_id).toMatch(UUID_RE);
    const appliedConfigPath = join(sb.desktopLibraryDir, `${desktopRecord.app_id}.json`);
    expect(existsSync(appliedConfigPath)).toBe(true);
    const primaryMeta = JSON.parse(readFileSync(join(sb.desktopLibraryDir, "_meta.json"), "utf8"));
    expect(primaryMeta.appliedId).toBe(desktopRecord.app_id);
    expect(primaryMeta.entries).toContainEqual(personal);
    const relaunch = await runQuiet([join(sb.box.bin, "splice"), "launch", "claude-desktop"], {
      cwd: sb.box.work, env: runEnv,
    });
    expect(relaunch.code, relaunch.text).toBe(0);
    expect(existsSync(sb.desktopLaunchLog)).toBe(true);
    const applied = JSON.parse(readFileSync(appliedConfigPath, "utf8"));
    for (const gateway of [applied, JSON.parse(readFileSync(besideConfigPath, "utf8"))]) {
      expect(gateway.inferenceGatewayBaseUrl).toBe(doorUrl);
      expect(gateway.inferenceCustomHeaders["x-splice-desktop"]).toBe("app");
      expect(gateway.inferenceModels[0].name).toBe("claude-mockchat--second-chat");
    }
    const turn = await fetch(doorUrl + "/v1/messages", {
      method: "POST", redirect: "error",
      headers: { ...applied.inferenceCustomHeaders, authorization: `Bearer ${credential}`,
        "anthropic-version": "2023-06-01", "content-type": "application/json" },
      body: JSON.stringify({ model: applied.inferenceModels[0].name, max_tokens: 64, stream: false,
        messages: [{ role: "user", content: "Use the changed Desktop model" }] }),
    });
    expect(turn.status).toBe(200);
    const reply = await turn.json() as { content: { text?: string }[] };
    expect(reply.content.some(block => block.text === "ok")).toBe(true);
    checkPersonalFiles();

    const disabled = await runQuiet([join(sb.box.bin, "splice"), "desktop", "off"], {
      cwd: sb.box.work,
      env: runEnv,
    });
    expect(disabled.code, disabled.text).toBe(0);
    assertAbsentNoFollow(appliedConfigPath);
    assertAbsentNoFollow(besideConfigPath);
    expect(readFileSync(join(sb.desktopLibraryDir, "_meta.json"), "utf8")).toBe(primaryMetaBefore);
    checkPersonalFiles();

    // A policy introduced after setup must refuse both public enable modes, including a new takeover.
    mkdirSync(dirname(sb.desktopManagedFile), { recursive: true });
    const locked = '{"managed":true}\n';
    writeFileSync(sb.desktopManagedFile, locked);
    const management = readFileSync(join(sb.state, "mgmt-key"), "utf8").trim();
    for (const replace_default of [false, true]) {
      const blocked = await fetch(`http://127.0.0.1:${sb.controlPort}/api/desktop/on`, {
        method: "POST", redirect: "error",
        headers: { authorization: `Bearer ${management}`, "content-type": "application/json" },
        body: JSON.stringify({ replace_default }),
      });
      expect(blocked.status).toBe(409);
      expect(await blocked.text()).toContain("managed configuration");
      expect(readFileSync(sb.desktopManagedFile, "utf8")).toBe(locked);
      expect(readFileSync(join(sb.desktopLibraryDir, "_meta.json"), "utf8")).toBe(primaryMetaBefore);
      expect(readdirSync(sb.desktopLibraryDir).sort()).toEqual(["_meta.json", otherId + ".json"].sort());
      assertAbsentNoFollow(besideMetaPath);
      assertAbsentNoFollow(besideConfigPath);
      checkPersonalFiles();
    }
  }, 120_000);

  test.skipIf(process.platform !== "darwin")(
    "3. macOS Applications launcher journey: installs account-neutral bundle in isolated Applications root, migrates ~/Applications, runs under LaunchServices PATH, uninstalls cleanly",
    async () => {
      const sb = newSandbox();
      sb.installStubDesktopBinary();
      sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
      sb.seedMinimalProviderTopology();
      seedSeatd(sb);

      // Pre-seed a legacy Splice-managed ~/Applications/Claude (Splice).app bundle.
      const legacyBundle = join(sb.box.home, "Applications", "Claude (Splice).app");
      mkdirSync(join(legacyBundle, "Contents", "MacOS"), { recursive: true });
      writeFileSync(join(legacyBundle, "Contents", ".splice-managed"), "managed by splice\n");
      writeFileSync(join(legacyBundle, "Contents", "MacOS", "claude-splice"), "#!/bin/sh\nexit 0\n");

      const runEnv = sb.env({ E2E_OR_KEY: "test-key" });

      await sb.startDaemon({ E2E_OR_KEY: "test-key" });
      const enabled = await runQuiet([join(sb.box.bin, "splice"), "desktop", "on", "--yes"], {
        cwd: sb.box.work,
        env: runEnv,
      });
      expect(enabled.code, enabled.text).toBe(0);

      // Default `splice desktop on` leaves regular Claude-3p untouched and installs/migrates `Claude (Splice).app`
      // into the isolated Applications root (never real /Applications) with an account-neutral script.
      assertAbsentNoFollow(join(sb.box.home, "Library", "Application Support", "Claude-3p"));
      const installedBundle = join(sb.macAppsDir, "Claude (Splice).app");

      const launcherExe = join(installedBundle, "Contents", "MacOS", "claude-splice");
      expect(lstatSync(join(installedBundle, "Contents", ".splice-managed")).isFile()).toBe(true);
      expect(lstatSync(launcherExe).isFile()).toBe(true);
      expect((statSync(launcherExe).mode & 0o111) !== 0).toBe(true);
      const launcherScript = readFileSync(launcherExe, "utf8");
      expect(launcherScript).not.toContain(sb.box.home);
      assertAbsentNoFollow(legacyBundle);

      // Run the generated launcher under strict LaunchServices minimal PATH=/usr/bin:/bin:/usr/sbin:/sbin
      // with NO host JAVA_HOME / SPLICE_JAVA / SPLICE_JAR leakage.
      const minimalEnv: Record<string, string> = {
        ...sanitizedHostEnv(),
        HOME: sb.box.home,
        PATH: "/usr/bin:/bin:/usr/sbin:/sbin",
        XDG_CONFIG_HOME: sb.configHome,
        XDG_DATA_HOME: join(sb.box.home, ".local", "share"),
        SPLICE_CONFIG: sb.configFile,
        SPLICE_SHARE_DIR: sb.box.share,
        SPLICE_BIN_DIR: sb.box.bin,
        SPLICE_STATE_DIR: sb.state,
        SPLICE_CONTROL_PORT: String(sb.controlPort),
        SPLICE_MAC_APPLICATIONS_DIR: sb.macAppsDir,
        E2E_OR_KEY: "test-key",
        JAVA_TOOL_OPTIONS: runEnv.JAVA_TOOL_OPTIONS ?? "",
      };
      rmSync(sb.desktopLaunchLog, { force: true });
      const launched = await runQuiet([launcherExe], {
        cwd: sb.box.work,
        env: minimalEnv,
        timeoutMs: 45_000,
      });
      expect(launched.code, launched.text).toBe(0);
      expect(existsSync(sb.desktopLaunchLog), `stub Claude.app was not launched:\n${launched.text}`).toBe(true);
      expect(readFileSync(sb.desktopLaunchLog, "utf8")).toContain("--user-data-dir=");

      // `splice uninstall --all` removes the isolated Applications bundle cleanly.
      await sb.stopDaemon();
      const uninstalled = await runQuiet([join(sb.box.bin, "splice"), "uninstall", "--all"], {
        cwd: sb.box.work,
        env: runEnv,
      });
      expect(uninstalled.code, uninstalled.text).toBe(0);
      assertAbsentNoFollow(installedBundle);
    },
    120_000,
  );

  test("4. deprecated legacy head commands (claudex, claude-grok, claudefw) keep working on both 0.7+ providers-only and 0.6.x [heads.*] configs with deprecation warnings and plain errors", async () => {
    // 4a. 0.7+ providers-only topology (no [heads.*]) with leftover ~/.local/bin/claudex, claude-grok, claudefw symlinks.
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
        "[providers.fireworks]",
        'dialect = "openai-chat"',
        'base_url = "http://127.0.0.1:1"',
        'auth = { kind = "api-key", env = "E2E_MOCK_KEY" }',
        'pinned_model = "accounts/fireworks/models/llama-v3p1-70b-instruct"',
        "[[providers.fireworks.models]]",
        'id = "accounts/fireworks/models/llama-v3p1-70b-instruct"',
        "context_window = 131072",
        "",
      ].join("\n"),
    );

    const shimDst = join(sbProvidersOnly.box.share, "splice-launch");
    const claudexLink = join(sbProvidersOnly.box.bin, "claudex");
    const grokLink = join(sbProvidersOnly.box.bin, "claude-grok");
    const fwLink = join(sbProvidersOnly.box.bin, "claudefw");
    const bogusLink = join(sbProvidersOnly.box.bin, "claude-nonexistent-xyz");
    symlinkSync(shimDst, claudexLink);
    symlinkSync(shimDst, grokLink);
    symlinkSync(shimDst, fwLink);
    symlinkSync(shimDst, bogusLink);

    const envProvidersOnly = sbProvidersOnly.env({ E2E_MOCK_KEY: "test-key-value" });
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

    rmSync(captureProvidersOnly, { force: true });
    const fwRun = await runQuiet([fwLink, "-p", "legacy fireworks"], {
      cwd: sbProvidersOnly.box.work,
      env: envProvidersOnly,
    });
    expect(fwRun.code, fwRun.text).toBe(0);
    expect(fwRun.text).toContain("claudefw is deprecated; running via claude-splice");
    const fwCaptured = JSON.parse(readFileSync(captureProvidersOnly, "utf8")) as {
      env: Record<string, string | null>;
    };
    expect(fwCaptured.env.ANTHROPIC_BASE_URL).toBe(`http://127.0.0.1:${sbProvidersOnly.controlPort}/door`);
    expect(fwCaptured.env.ANTHROPIC_MODEL).toContain("claude-fireworks--");
    expect(fwCaptured.env.ANTHROPIC_MODEL).toContain("v3p1-70b-instruct");
    expect(readFileSync(settingsPath, "utf8")).toBe(settingsBefore);

    // Truly unknown command prints a plain actionable error via splice-launch-error 1 (no raw JSON blob).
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

    const envWithHeads = sbWithHeads.env({ E2E_MOCK_KEY: "test-key-value" });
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
