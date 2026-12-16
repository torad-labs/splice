// Tier 1 Environment E2E Matrix — hermetic temp-HOME + real Bun PTY + loopback Cloudflare R2
// mock server against the real install.sh, real packaged splice.jar, real splice-launch, and
// real ManagedSettingsInstaller. Linux + macOS compatible, zero Docker overhead.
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
import {
  createEnvSandbox,
  currentSeatdPlatform,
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

function newSandbox(): EnvSandbox {
  const sb = createEnvSandbox(r2);
  activeSandboxes.push(sb);
  r2.corruptSeatd = false;
  r2.resetRequests();
  return sb;
}

function assertSeatdBundleInstalled(sb: EnvSandbox): void {
  const dir = join(sb.box.share, "seatd", r2.seatdVersion);
  const seatdBin = join(dir, "seatd");
  const seatLink = join(dir, "seat");
  const pipeLink = join(dir, "seatd-pipe");

  expect(existsSync(seatdBin), `missing ${seatdBin}`).toBe(true);
  expect(lstatSync(seatdBin).isFile()).toBe(true);
  expect((statSync(seatdBin).mode & 0o111) !== 0).toBe(true);

  expect(lstatSync(seatLink).isSymbolicLink()).toBe(true);
  expect(readlinkSync(seatLink)).toBe("seatd");
  expect(lstatSync(pipeLink).isSymbolicLink()).toBe(true);
  expect(readlinkSync(pipeLink)).toBe("seatd");

  expect(existsSync(join(dir, "LICENSE"))).toBe(true);
  expect(existsSync(join(dir, "THIRD_PARTY_NOTICES.md"))).toBe(true);
  const screenLib = process.platform === "darwin" ? "libseatd_screen.dylib" : "libseatd_screen.so";
  expect(existsSync(join(dir, screenLib)), `missing ${screenLib}`).toBe(true);

  const binSeatd = join(sb.box.bin, "seatd");
  const binSeat = join(sb.box.bin, "seat");
  expect(lstatSync(binSeatd).isSymbolicLink()).toBe(true);
  expect(lstatSync(binSeat).isSymbolicLink()).toBe(true);
  expect(readlinkSync(binSeatd)).toBe(seatdBin);
  expect(readlinkSync(binSeat)).toBe(seatLink);
}

/** What a published 0.7.0 laid: a launchable seatd the person took, with no archive receipt to vouch for it. */
function seedPublishedSeatd(sb: EnvSandbox): string {
  const dir = join(sb.box.share, "seatd", r2.seatdVersion);
  cpSync(dirname(r2.fixtureProgram), dir, { recursive: true, verbatimSymlinks: true });
  const program = join(dir, "seatd");
  writeFileSync(program, "#!/bin/sh\nprintf 'published\\n'\n");
  chmodSync(program, 0o755);
  for (const link of ["seatd", "seat"]) symlinkSync(join(dir, link), join(sb.box.bin, link));
  writeFileSync(join(sb.state, "seatd.json"), '{"choice":"opted_in"}\n');
  return program;
}

function seatdOutput(program: string): string {
  const launched = Bun.spawnSync([program]);
  expect(launched.exitCode, launched.stderr.toString()).toBe(0);
  return launched.stdout.toString().trim();
}

function seatdRequests(): number {
  return r2.requests.filter((p) => p.includes("seatd-")).length;
}

function pinnedReceipt(): string {
  const pin = JSON.parse(readFileSync(r2.seatdPinFile, "utf8")) as {
    platforms: Record<string, { sha256: string }>;
  };
  return `.archive-sha256-${pin.platforms[currentSeatdPlatform()]!.sha256.toLowerCase()}`;
}

/** `curl ... | bash`, the way the README installs and re-installs: nothing can be asked, every file is verified. */
function pipedInstall(sb: EnvSandbox) {
  return runPty(["bash", "-c", 'cat "$1" | bash', "bash", r2.installerCopy], {
    cwd: sb.box.work,
    env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.latestUrl }),
    timeoutMs: 90_000,
  });
}

beforeAll(async () => {
  artifacts = packagedArtifacts();
  scratchRoot = mkdtempSync(join(tmpdir(), "splice-env-e2e-r2-"));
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

describe("Tier 1 Environment E2E Matrix", () => {
  // ── 1a. Clean piped install against Cloudflare-only R2 (/latest/) ─────────────────────────────
  test("1a. piped install.sh stays non-blocking (--show), verifies R2 SHA-256 without calling gh, directs to splice setup", async () => {
    const sb = newSandbox();

    const run = await runPty(
      ["bash", "-c", 'cat "$1" | bash', "bash", r2.installerCopy],
      {
        cwd: sb.box.work,
        env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.latestUrl }),
        timeoutMs: 45_000,
      },
    );

    expect(run.code, run.text).toBe(0);
    expect(existsSync(sb.ghLog)).toBe(false);
    expect(r2.requests).toContain("/latest/sha256sums.txt");
    expect(r2.requests).toContain("/latest/splice.jar");
    expect(r2.requests).toContain("/latest/splice-launch");
    expect(r2.requests.some((p) => p.includes("seatd-"))).toBe(false);

    expect(run.text).not.toContain("attestation");
    expect(run.text).not.toContain("Install seatd? [y/N]");
    expect(run.text).toContain("To add seatd later, run: splice setup --update");
    expect(run.text).toContain("Next:  splice setup");
    expect(run.text).not.toContain("Next:  splice setup --update");
    expect(run.text).not.toContain("Everything checks out.");
    expect(run.text).not.toContain("then turns on Claude");
    expect(run.text).not.toContain("# run Claude Code on splice");

    expect(existsSync(join(sb.box.bin, "splice"))).toBe(true);
    expect(existsSync(join(sb.box.share, "splice.jar"))).toBe(true);
    expect(existsSync(join(sb.box.share, "splice-launch"))).toBe(true);
    expect(existsSync(join(sb.box.share, "managed-install"))).toBe(true);
  }, 60_000);

  test("empty install: rerun and setup never confuse a starter with a connection", async () => {
    const sb = newSandbox();
    const opts = { cwd: sb.box.work, env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.latestUrl }) };
    const cli = join(sb.box.bin, "splice");
    for (const pass of ["install", "rerun"]) {
      const result = await runQuiet(["bash", r2.installerCopy], opts);
      expect(result.code, pass + result.text).toBe(0);
      expect(result.text).toContain("Next:  splice setup ");
      expect(result.text).not.toContain("Next:  splice setup --update");
    }
    const setup = await runQuiet([cli, "setup"], opts);
    expect(setup.code, setup.text).toBe(0);
    expect(setup.text).toContain("No provider configured yet");
    expect(setup.text).not.toMatch(/^ +claude-splice *$/m);
    expect(setup.text).not.toContain("Everything checks out.");
    const alias = await runQuiet([cli, "remote", "add", "http://127.0.0.1:1", "--as", "claude-splice"], opts);
    expect(alias.code).not.toBe(0);
    expect(alias.text).toContain("reserved");
    writeFileSync(sb.configFile, '[remote.claude-remote]\nurl = "http://127.0.0.1:3097/door"\n');
    const remote = await runQuiet([cli, "setup", "--next"], opts);
    expect(remote.code, remote.text).toBe(0);
    expect(remote.text.trim()).toBe("splice remote");
    sb.seedMinimalProviderTopology();
    const existing = await runQuiet([cli, "setup", "--next"], opts);
    expect(existing.code, existing.text).toBe(0);
    expect(existing.text.trim()).toBe("splice setup --update");
    writeFileSync(sb.configFile, '[providers.claude]\ndialect = "anthropic-passthrough"\nbase_url = "https://api.anthropic.com"\nauth = { kind = "client" }\n');
    const login = await runQuiet([cli, "login", "claude"], opts);
    expect(login.code, login.text).not.toBe(0);
    expect(login.text).toContain("splice login --no-browser");
    expect(login.text).not.toContain("IOException");
  }, 120_000);

  // ── 1b. Interactive TTY install.sh installing full seatd bundle ───────────────────────────────
  test("1b. interactive bash install.sh verifies R2 SHA-256 without calling gh and installs full seatd bundle + bin links", async () => {
    const sb = newSandbox();

    const run = await runPty(["bash", r2.installerCopy], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.versionUrl }),
      steps: [
        { match: "Install seatd? [y/N] ", reply: "y\n" },
      ],
      timeoutMs: 45_000,
    });

    expect(run.code, run.text).toBe(0);
    expect(existsSync(sb.ghLog)).toBe(false);
    expect(r2.requests).toContain(`/v${r2.gatewayVersion}/${r2.seatdAsset}`);
    assertSeatdBundleInstalled(sb);
    const consent = readFileSync(join(sb.state, "seatd.json"), "utf8");
    expect(consent).toContain("opted_in");
  }, 60_000);

  // ── 2. splice desktop on: missing seatd -> prompted -> installed -> Desktop enabled -> managed policy ─
  test("2. splice desktop on installs missing seatd from loopback R2, enables Desktop, and merges managed policy via sudo", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    sb.makeManagedDirReadOnly();
    await sb.startDaemon();

    const run = await runPty([join(sb.box.bin, "splice"), "desktop", "on"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      steps: [
        { match: "Install seatd? [y/N] ", reply: "y\n" },
      ],
      timeoutMs: 45_000,
    });

    expect(run.code, run.text).toBe(0);
    expect(run.text).not.toContain("Skip for now");
    expect(run.text).toContain("Claude (Splice) gateway mode is on");
    expect(r2.requests).toContain(`/v${r2.gatewayVersion}/${r2.seatdAsset}`);
    assertSeatdBundleInstalled(sb);

    // Default Claude Desktop 3P library stays untouched; isolated claude-splice gateway profile is applied.
    expect(existsSync(join(sb.desktopLibraryDir, "_meta.json"))).toBe(false);
    const isolatedMetaPath = join(
      dirname(dirname(sb.desktopLibraryDir)),
      "claude-splice",
      "Claude-3p",
      "configLibrary",
      "_meta.json",
    );
    expect(existsSync(isolatedMetaPath), `missing ${isolatedMetaPath}\n${run.text}`).toBe(true);
    const meta = JSON.parse(readFileSync(isolatedMetaPath, "utf8")) as { appliedId?: string };
    expect(meta.appliedId).toBe("7148b1a4-cf16-4acb-8147-275ca39063b2");

    // Managed policy installed through stubbed sudo with mode 0644 and both required keys.
    expect(existsSync(sb.sudoLog), `sudo was not invoked\n${run.text}`).toBe(true);
    expect(readFileSync(sb.sudoLog, "utf8")).toContain("install -m 0644");
    expect(existsSync(sb.managedFile), `missing ${sb.managedFile}`).toBe(true);
    expect(statSync(sb.managedFile).mode & 0o777).toBe(0o644);
    const managed = JSON.parse(readFileSync(sb.managedFile, "utf8")) as Record<string, unknown>;
    expect(managed.processWrapper).toBe(join(sb.state, "desktop-launch"));
    expect(managed.parentSettingsBehavior).toBe("merge");
  }, 60_000);

  // ── 3. Upgrade path with 0.6.4 multi-head topology ────────────────────────────────────────────
  test("3. upgrading a 0.6.4 multi-head install preserves splice.toml byte-for-byte, keeps rollback copy, directs to setup --update", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile, { previousVersion: r2.previousVersion });
    const beforeToml = sb.seedMultiHead064Topology();
    // Simulate a 0.6.4 user who already had `claude` wrapped onto splice-launch alongside custom heads.
    Bun.spawnSync(["ln", "-sfn", join(sb.box.share, "splice-launch"), join(sb.box.bin, "claude")]);

    const run = await runPty(
      ["bash", "-c", 'cat "$1" | bash', "bash", r2.installerCopy],
      {
        cwd: sb.box.work,
        env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.latestUrl }),
        timeoutMs: 45_000,
      },
    );

    expect(run.code, run.text).toBe(0);
    expect(readFileSync(sb.configFile, "utf8")).toBe(beforeToml);

    const releasesDir = join(sb.box.share, "releases");
    expect(existsSync(join(releasesDir, r2.previousVersion, "splice.jar"))).toBe(true);
    expect(readlinkSync(join(releasesDir, "previous"))).toBe(r2.previousVersion);
    expect(readlinkSync(join(releasesDir, "current"))).toBe(r2.gatewayVersion);

    for (const cmd of ["splice", "claudex", "claude-grok", "claude"]) {
      expect(existsSync(join(sb.box.bin, cmd)), `missing wrapper ${cmd}`).toBe(true);
    }

    expect(run.text).toContain("Next:  splice setup --update");
    expect(run.text).not.toContain("Next:  splice setup     #");
  }, 60_000);

  // ── 4. Managed policy non-destructive merge preserves org keys + creates backup ───────────────
  test("4. splice desktop wrapper --install preserves existing orgPolicyKey, writes backup, sets merge + processWrapper (0644)", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    const original = JSON.stringify({ orgPolicyKey: "keep-me", parentSettingsBehavior: "first-wins" }, null, 2) + "\n";
    writeFileSync(sb.managedFile, original);
    chmodSync(sb.managedFile, 0o644);
    sb.makeManagedDirReadOnly();

    const first = await runQuiet([join(sb.box.bin, "splice"), "desktop", "wrapper", "--install"], {
      cwd: sb.box.work,
      env: sb.env(),
    });
    expect(first.code, first.text).toBe(0);
    expect(first.text).toContain("installed managed settings");
    expect(first.text).toContain("using sudo");
    expect(existsSync(sb.sudoLog)).toBe(true);

    expect(statSync(sb.managedFile).mode & 0o777).toBe(0o644);
    const merged = JSON.parse(readFileSync(sb.managedFile, "utf8")) as Record<string, unknown>;
    expect(merged.orgPolicyKey).toBe("keep-me");
    expect(merged.parentSettingsBehavior).toBe("merge");
    expect(merged.processWrapper).toBe(join(sb.state, "desktop-launch"));

    const backups = readdirSync(sb.managedDir).filter((name) => name.startsWith("managed-settings.json.splice-backup-"));
    expect(backups.length).toBe(1);
    expect(readFileSync(join(sb.managedDir, backups[0]!), "utf8")).toBe(original);

    const second = await runQuiet([join(sb.box.bin, "splice"), "desktop", "wrapper", "--install"], {
      cwd: sb.box.work,
      env: sb.env(),
    });
    expect(second.code, second.text).toBe(0);
    expect(second.text).toContain("already hold both Splice keys");
  }, 45_000);

  // ── 5. Side-by-side Desktop launch without seatd prompts instead of silently bypassing ────────
  test("5. splice launch claude-desktop without seatd shows missing-seatd recovery menu instead of bypassing", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    sb.installStubDesktopBinary();

    const run = await runPty([join(sb.box.bin, "splice"), "launch", "claude-desktop"], {
      cwd: sb.box.work,
      env: sb.env(),
      steps: [{ match: "Choose [1-3] (default 1): ", reply: "3\n" }],
      timeoutMs: 30_000,
    });

    expect(run.code, run.text).toBe(0);
    expect(run.text).toContain("seatd is not installed");
    expect(run.text).toContain("[1] Install seatd now");
    expect(run.text).toContain("[2] Launch basic side-by-side without seatd");
    expect(run.text).toContain("[3] Cancel");
    expect(existsSync(sb.desktopLaunchLog)).toBe(false);
    expect(r2.requests.some((p) => p.includes("seatd-"))).toBe(false);
  }, 45_000);

  // ── 6. Upgrade declining Claude Desktop and seatd leaves terminal heads/config intact ─────────
  test("6. splice setup --update declining seatd and Claude Desktop exits 0, downloads no seatd, keeps heads/config intact", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    const beforeToml = sb.seedMultiHead064Topology();
    sb.installStubDesktopBinary();

    // Link existing multi-head wrappers before running `splice setup --update`.
    const linkRun = await runQuiet([join(sb.box.bin, "splice"), "install", "--all"], {
      cwd: sb.box.work,
      env: sb.env(),
    });
    expect(linkRun.code, linkRun.text).toBe(0);

    const run = await runPty([join(sb.box.bin, "splice"), "setup", "--update"], {
      cwd: sb.box.work,
      env: sb.env(),
      steps: [
        { match: "Install seatd? [y/N] ", reply: "n\n" },
        { match: "space ticks a row · enter continues", reply: "\r" },
        { match: "Install seatd and enable Claude (Splice) gateway mode? [Y/n] ", reply: "n\n" },
      ],
      trailingReplies: [
        { match: "space ticks a row · enter continues", reply: "\r" },
        { match: " [y/N] ", reply: "n\n" },
        { match: " [Y/n] ", reply: "n\n" },
      ],
      timeoutMs: 45_000,
    });

    expect(run.code, run.text).toBe(0);
    expect(run.text).toContain("Claude (Splice) gateway mode needs seatd");
    expect(r2.requests.some((p) => p.includes("seatd-"))).toBe(false);
    expect(existsSync(join(sb.box.share, "seatd"))).toBe(false);
    expect(readFileSync(sb.configFile, "utf8")).toBe(beforeToml);
    expect(existsSync(join(sb.box.bin, "claudex"))).toBe(true);
    expect(existsSync(join(sb.box.bin, "claude-grok"))).toBe(true);
  }, 60_000);

  // ── 7a. Corrupt seatd SHA-256 on loopback R2 -> clean rejection, recovery menu, retry heals ───
  test("7a. corrupt seatd SHA-256 rejects cleanly with [1] Retry / [2] Continue / [3] Cancel, no partial files, and heals on Retry", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    await sb.startDaemon();

    // First: corrupt download + Cancel leaves zero partial or staging files.
    r2.corruptSeatd = true;
    const cancelled = await runPty([join(sb.box.bin, "splice"), "desktop", "on"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      steps: [
        { match: "Install seatd? [y/N] ", reply: "y\n" },
        { match: "Choose [1-3] (default 1): ", reply: "3\n" },
      ],
      timeoutMs: 45_000,
    });

    expect(cancelled.code, cancelled.text).toBe(1);
    expect(cancelled.text.toLowerCase()).toContain("checksum");
    expect(cancelled.text).toContain("[1] Retry");
    expect(cancelled.text).toContain("[2] Continue without seatd");
    expect(cancelled.text).toContain("[3] Cancel");
    expect(existsSync(join(sb.box.share, "seatd", r2.seatdVersion))).toBe(false);
    const seatdRoot = join(sb.box.share, "seatd");
    if (existsSync(seatdRoot)) {
      const leftover = readdirSync(seatdRoot).filter((name) => name.startsWith(".staging-"));
      expect(leftover).toEqual([]);
    }

    // Second: corrupt download -> heal server -> pick [1] Retry -> succeeds and enables Desktop!
    r2.corruptSeatd = true;
    const healed = await runPty([join(sb.box.bin, "splice"), "desktop", "on", "--yes"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      steps: [
        { match: "Install seatd? [y/N] ", reply: "y\n" },
        {
          match: "Choose [1-3] (default 1): ",
          onMatch: () => {
            r2.corruptSeatd = false;
          },
          reply: "1\n",
        },
      ],
      timeoutMs: 45_000,
    });

    expect(healed.code, healed.text).toBe(0);
    assertSeatdBundleInstalled(sb);
    expect(existsSync(sb.managedFile), `missing ${sb.managedFile}`).toBe(true);
  }, 60_000);

  // ── 7b. Org MDM /etc/claude-desktop/managed-settings.json blocks Desktop (including side-by-side) ─
  test("7b. org MDM desktop managed-settings blocks Claude Desktop and offers terminal / blocking path alternatives", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sb.seedMinimalProviderTopology();

    // Pre-install seatd via loopback R2 so `desktop on` reaches the daemon MDM check directly.
    const seatdRun = await runPty([join(sb.box.bin, "splice"), "offer-seatd-pipe"], {
      cwd: sb.box.work,
      env: sb.env(),
      steps: [{ match: "Install seatd? [y/N] ", reply: "y\n" }],
      timeoutMs: 30_000,
    });
    expect(seatdRun.code, seatdRun.text).toBe(0);
    assertSeatdBundleInstalled(sb);

    // Plant the org MDM file and start the real daemon pointing at it.
    mkdirSync(dirname(sb.desktopManagedFile), { recursive: true });
    writeFileSync(sb.desktopManagedFile, '{"managed": true}\n');
    await sb.startDaemon();

    const run = await runPty([join(sb.box.bin, "splice"), "desktop", "on", "--yes"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      steps: [{ match: "Choose [1-2] (default 1): ", reply: "1\n" }],
      timeoutMs: 30_000,
    });

    // Choosing the terminal alternative does not mean Desktop was enabled.
    expect(run.code, run.text).toBe(1);
    expect(run.text).toContain("Organization managed configuration blocks Claude Desktop (including side-by-side profiles)");
    expect(run.text).not.toContain("Launch isolated side-by-side");
    expect(run.text).toContain("[1] Use terminal splice launch claude");
    expect(run.text).toContain("[2] Show blocking path");
    expect(run.text).toContain("Run: splice launch claude");
  }, 60_000);

  // ── 8. A recut of the SAME version: the route a person actually has from a published 0.7.0 ────
  test("8. a same-version recut reaches a consented seatd through install.sh only, after verification, and a failure or repeat changes nothing more", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    const program = seedPublishedSeatd(sb);
    expect(seatdOutput(program)).toBe("published");

    // The fixture updater compares only versions, and this one is already installed: the recut is
    // not reachable that way, and seatd stays as it was (with zero calls to gh).
    const upgrade = await runQuiet([join(sb.box.bin, "splice"), "upgrade", "--to", `v${r2.gatewayVersion}`], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.versionUrl }),
      timeoutMs: 120_000,
    });
    expect(upgrade.code, upgrade.text).toBe(0);
    expect(existsSync(sb.ghLog)).toBe(false);
    expect(upgrade.text).toContain(`${r2.gatewayVersion} is already installed`);
    expect(seatdRequests()).toBe(0);
    expect(seatdOutput(program)).toBe("published");

    // Re-running the installer with a seatd archive that fails its checksum: the install lands, the failure is said
    // with the command to retry, and the launchable seatd is exactly what it was.
    r2.corruptSeatd = true;
    const failed = await pipedInstall(sb);
    expect(failed.code, failed.text).toBe(0);
    expect(failed.text.toLowerCase()).toContain("checksum");
    expect(failed.text).toContain("splice setup --update");
    expect(seatdRequests()).toBe(1);
    expect(seatdOutput(program)).toBe("published");
    expect(existsSync(join(sb.box.share, "seatd", r2.seatdVersion, pinnedReceipt()))).toBe(false);
    expect(readdirSync(join(sb.box.share, "seatd")).filter((n) => n.startsWith(".staging-"))).toEqual([]);

    // The same command with a good archive: the jar is verified and landed first, then seatd is replaced with no
    // question, the old bundle kept for rollback.
    r2.corruptSeatd = false;
    r2.resetRequests();
    const refreshed = await pipedInstall(sb);
    expect(refreshed.code, refreshed.text).toBe(0);
    expect(refreshed.text).not.toContain("Install seatd?");
    const verified = refreshed.text.indexOf("verifying sha256");
    const installedSeatd = refreshed.text.indexOf(`Installed seatd ${r2.seatdVersion}`);
    expect(verified).toBeGreaterThanOrEqual(0);
    expect(installedSeatd).toBeGreaterThan(verified);
    expect(seatdRequests()).toBe(1);
    expect(seatdOutput(program)).toBe(`${r2.seatdVersion} ${currentSeatdPlatform()}`);
    assertSeatdBundleInstalled(sb);
    expect(existsSync(join(sb.box.share, "seatd", r2.seatdVersion, pinnedReceipt()))).toBe(true);
    const saved = readdirSync(join(sb.box.share, "seatd", ".rollback"));
    expect(saved.length).toBe(1);
    expect(seatdOutput(join(sb.box.share, "seatd", ".rollback", saved[0]!, "seatd"))).toBe("published");
    expect(readFileSync(join(sb.state, "seatd.json"), "utf8")).toContain("opted_in");

    // The shell installer re-fetches Splice artifacts, but no seatd archive should be requested again.
    r2.resetRequests();
    const again = await pipedInstall(sb);
    expect(again.code, again.text).toBe(0);
    expect(seatdRequests()).toBe(0);
    expect(readdirSync(join(sb.box.share, "seatd", ".rollback")).length).toBe(1);
    expect(seatdOutput(program)).toBe(`${r2.seatdVersion} ${currentSeatdPlatform()}`);
  }, 360_000);

  // ── 8b. Someone who never took seatd is not given it by a recut ───────────────────────────────
  test("8b. re-running install.sh over a same-version install does not fetch seatd for someone who never took it", async () => {
    const sb = newSandbox();
    sb.seedInstalled(artifacts.jarPath, artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    const program = seedPublishedSeatd(sb);
    writeFileSync(join(sb.state, "seatd.json"), '{"choice":"declined"}\n');

    const run = await pipedInstall(sb);
    expect(run.code, run.text).toBe(0);
    expect(seatdRequests()).toBe(0);
    expect(seatdOutput(program)).toBe("published");
    expect(readFileSync(join(sb.state, "seatd.json"), "utf8")).toContain("declined");
  }, 150_000);
});
