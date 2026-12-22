// Only an explicitly disposable Mac may use the system Applications and managed-policy paths.
// The redirected home and linked-Java case never supplies that evidence.

import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import {
  existsSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir, userInfo } from "node:os";
import { dirname, join } from "node:path";
import { waitForDaemonHealth } from "../src/lib/private-daemon.ts";
import { cloneDirectoryCoW } from "../src/matrix/cell-runner.ts";
import { startInCellMocks } from "../src/matrix/in-cell-mocks.ts";
import { installOwnedNohup, stopChild } from "../fixtures/owned-nohup.ts";
import { journey, unavailable } from "../src/matrix/journey-results.ts";
import {
  buildMatrixSharedBundle, installSpliceFilesIntoHome, seedSeatdOnPath,
  type CellSeedContext, type MatrixSharedBundle,
} from "../src/matrix/seeders.ts";
import { doctorReport, assertClosed, combinedProfile } from "./host-transitions.ts";
import { allocateFreePort, runQuiet, sanitizedHostEnv } from "./env-e2e-harness.ts";

const isMac = process.platform === "darwin";
const isDisposableMacVm = isMac && process.env.SPLICE_E2E_DISPOSABLE_MACOS === "1";

let scratchRoot = "";
let bundle!: MatrixSharedBundle;
let mocks!: Awaited<ReturnType<typeof startInCellMocks>>;

beforeAll(async () => {
  if (!isMac) return;
  scratchRoot = mkdtempSync(join(tmpdir(), "splice-macos-conv-"));
  bundle = buildMatrixSharedBundle(scratchRoot);
  mocks = await startInCellMocks({
    jarPath: bundle.jarPath,
    shimFile: bundle.shimFile,
    installerPath: bundle.installerPath,
    gatewayVersion: bundle.gatewayVersion,
    previousVersion: bundle.previousVersion,
    seatdAssets: bundle.seatdAssets,
    holdDir: join(scratchRoot, "holds"),
    readyFile: join(scratchRoot, "mocks-ready.json"),
    requestsFile: join(scratchRoot, "mocks-requests.log"),
  });
});

afterAll(() => {
  mocks?.stop();
  if (scratchRoot) rmSync(scratchRoot, { recursive: true, force: true });
});

function macCase(id: string, title: string, disposable: boolean, run: () => Promise<void>) {
  const isolation = disposable ? "macos-disposable" : "portable";
  const supported = disposable ? isDisposableMacVm : isMac;
  if (isMac && !supported) unavailable(id, isolation, "Requires a disposable macOS VM");
  test.skipIf(!supported)(id + " " + title, () => journey(id, isolation, run), 180_000);
}

describe("macOS host conventions", () => {
  macCase("macos.linked-java", "stock Bash, minimal PATH, app migration and removal", false, async () => {
    // Clone the home before migration; the source must remain untouched.
    const goldenHome = join(scratchRoot, "golden-home");
    mkdirSync(join(goldenHome, ".claude", "skills", "mac-personal-skill"), { recursive: true });
    writeFileSync(join(goldenHome, ".claude", "settings.json"), '{"theme":"dark"}\n');
    writeFileSync(
      join(goldenHome, ".claude", "skills", "mac-personal-skill", "SKILL.md"),
      "# Keep macOS skill\n",
    );
    // Seed a legacy `~/Applications/Claude (Splice).app` bundle to prove migration to the target Applications dir.
    const legacyBundle = join(goldenHome, "Applications", "Claude (Splice).app", "Contents", "MacOS");
    mkdirSync(legacyBundle, { recursive: true });
    writeFileSync(join(legacyBundle, "..", ".splice-managed"), "managed by splice\n");
    writeFileSync(join(legacyBundle, "claude-splice-launcher"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });

    const clonedHome = join(scratchRoot, "cloned-home-1");
    const t0 = performance.now();
    cloneDirectoryCoW(goldenHome, clonedHome);
    expect(performance.now() - t0).toBeLessThan(2_000);
    expect(readFileSync(join(clonedHome, ".claude", "settings.json"), "utf8")).toBe('{"theme":"dark"}\n');

    const isolatedApps = join(scratchRoot, "IsolatedApplications");
    const stubClaudeApp = join(isolatedApps, "Claude.app", "Contents", "MacOS");
    mkdirSync(stubClaudeApp, { recursive: true });
    const desktopLog = join(scratchRoot, "mac-desktop.log");
    writeFileSync(
      join(stubClaudeApp, "Claude"),
      `#!/bin/sh\necho "$@" >> "${desktopLog}"\nexit 0\n`,
      { mode: 0o755 },
    );

    const toolsDir = join(scratchRoot, "mac-tools");
    mkdirSync(toolsDir, { recursive: true });
    writeFileSync(
      join(toolsDir, "claude"),
      `#!/bin/sh\nexec "${process.execPath}" "${bundle.wireClaudeScript}" "$@"\n`,
      { mode: 0o755 },
    );

    // Pre-link machine's Java 21 where install.sh discovers system JVMs or JAVA_HOME, while keeping
    // `java` OFF the minimal LaunchServices PATH (`/usr/bin:/bin:/usr/sbin:/sbin`)!
    const realJava = Bun.which("java")!;
    const javaHome = dirname(dirname(realJava));
    const controlPort = allocateFreePort();
    const headPort = allocateFreePort();

    const installRun = await runQuiet(["/bin/bash", bundle.installerPath], {
      cwd: clonedHome,
      env: {
        HOME: clonedHome,
        JAVA_HOME: javaHome,
        PATH: "/usr/bin:/bin:/usr/sbin:/sbin",
        TMPDIR: scratchRoot,
        SPLICE_JAR: bundle.jarPath,
        SPLICE_SHIM: bundle.shimFile,
        SPLICE_RELEASE_BASE_URL: mocks.ready.latestUrl,
        SPLICE_CONTROL_PORT: String(controlPort),
        JAVA_TOOL_OPTIONS: `-Duser.home=${clonedHome} -Dsplice.seatdPinFile=${bundle.seatdPinFile} -Dsplice.managedSettingsDir=${join(scratchRoot, "empty-cc-policy")} -Dsplice.desktopManagedFile=${join(scratchRoot, "empty-cd-policy.json")}`,
        SPLICE_MAC_APPLICATIONS_DIR: isolatedApps,
        SPLICE_NONINTERACTIVE: "1",
      },
      timeoutMs: 90_000,
    });
    expect(installRun.code).toBe(0);
    expect(existsSync(join(clonedHome, ".local/share/splice/java"))).toBe(true);

    // Run `splice version` under LaunchServices' exact bare PATH (`/usr/bin:/bin:/usr/sbin:/sbin`) with NO JAVA_HOME!
    const bareVersion = await runQuiet([join(clonedHome, ".local/bin/splice"), "version"], {
      cwd: clonedHome,
      env: {
        HOME: clonedHome,
        PATH: "/usr/bin:/bin:/usr/sbin:/sbin",
        TMPDIR: scratchRoot,
      },
    });
    expect(bareVersion.code).toBe(0);
    expect(bareVersion.text).toContain(`splice ${bundle.gatewayVersion}`);

    // Configure topology, boot daemon, enable Desktop (installing Claude (Splice).app & migrating legacy ~/Applications),
    // drive a real door turn, then uninstall cleanly.
    const configDir = join(clonedHome, ".config", "splice");
    mkdirSync(configDir, { recursive: true });
    writeFileSync(
      join(configDir, "splice.toml"),
      [
        "[daemon]",
        `control_port = ${controlPort}`,
        "auto_update = false", "refresh_prices = false",
        "",
        "[providers.mockchat]",
        'dialect = "openai-chat"',
        `base_url = "${mocks.ready.chatBaseUrl}"`,
        'auth = { kind = "api-key", env = "E2E_MAC_KEY" }',
        "[[providers.mockchat.models]]",
        'id = "mock-chat"',
        "context_window = 128000",
        "",
        "[heads.mockchat]",
        'provider = "mockchat"',
        `port = ${headPort}`,
        'discovery_prefix = "claude-mockchat--"',
        'pinned_model = "mock-chat"',
      ].join("\n") + "\n",
      { mode: 0o600 },
    );

    const macEnv: Record<string, string> = {
      ...sanitizedHostEnv(),
      HOME: clonedHome,
      PATH: `${join(clonedHome, ".local/bin")}:${toolsDir}:/usr/bin:/bin:/usr/sbin:/sbin`,
      TMPDIR: scratchRoot,
      E2E_MAC_KEY: "mac-test-key",
      SPLICE_CONTROL_PORT: String(controlPort),
      SPLICE_MAC_APPLICATIONS_DIR: isolatedApps,
      SPLICE_JVM_OPTS: "-Xms64m -Xmx192m -Dsplice.noSystemBrowser=1",
      JAVA_TOOL_OPTIONS: `-Djdk.console=java.base -Duser.home=${clonedHome} -Dsplice.seatdPinFile=${bundle.seatdPinFile} -Dsplice.managedSettingsDir=${join(scratchRoot, "empty-cc-policy")} -Dsplice.desktopManagedFile=${join(scratchRoot, "empty-cd-policy.json")}`,
    };

    const stopDetached = installOwnedNohup(toolsDir);
    const daemonProc = Bun.spawn([join(clonedHome, ".local/bin/splice"), "daemon"], {
      cwd: clonedHome,
      env: macEnv,
      stdout: "ignore",
      stdin: "ignore",
      stderr: "ignore",
    });
    try {
      await waitForDaemonHealth(daemonProc, controlPort);

      const mgmtKey = readFileSync(join(clonedHome, ".splice/state/mgmt-key"), "utf8").trim();
      const onRes = await fetch(`http://127.0.0.1:${controlPort}/api/desktop/on`, {
        method: "POST",
        headers: { authorization: `Bearer ${mgmtKey}`, "content-type": "application/json" },
        body: JSON.stringify({}),
      });
      expect(onRes.ok).toBe(true);

      const besideMeta = join(
        clonedHome,
        "Library/Application Support/claude-splice/Claude-3p/configLibrary/_meta.json",
      );
      expect(existsSync(besideMeta)).toBe(true);
      expect(existsSync(join(isolatedApps, "Claude (Splice).app"))).toBe(true);
      expect(existsSync(join(clonedHome, "Applications", "Claude (Splice).app"))).toBe(false);

      const doorTurn = await runQuiet([join(clonedHome, ".local/bin/claude-splice"), "-p", "mac door check"], {
        cwd: clonedHome,
        env: macEnv,
      });
      expect(doorTurn.code).toBe(0);
      expect(doorTurn.text).toContain("Hello from the matrix mock. END");
    } finally {
      await Promise.all([stopChild(daemonProc), stopDetached()]);
    }

    const uninst = await runQuiet([join(clonedHome, ".local/bin/splice"), "uninstall", "--all"], {
      cwd: clonedHome,
      env: macEnv,
    });
    expect(uninst.code, uninst.text).toBe(0);
    expect(existsSync(join(clonedHome, ".local/bin/splice"))).toBe(false);
    expect(readFileSync(join(clonedHome, ".claude/settings.json"), "utf8")).toBe('{"theme":"dark"}\n');
    expect(existsSync(join(isolatedApps, "Claude (Splice).app"))).toBe(false);
    expect(existsSync(join(legacyBundle, "claude-splice-launcher"))).toBe(true);
  });

  macCase("H2a", "custom state + port and competing selectors under a real default listener", true, async () => {
    const home = mkdtempSync(join(scratchRoot, "profile-"));
    const tools = join(home, "tools");
    mkdirSync(tools);
    const ctx: CellSeedContext = {
      bundle, hostHome: home, guestHome: home, hostTools: tools, guestTools: tools,
      hostOut: scratchRoot, guestOut: scratchRoot, hostDesktopBinDir: "/Applications",
      hostEtcClaudeCode: "/Library/Application Support/ClaudeCode",
      guestEtcClaudeCode: "/Library/Application Support/ClaudeCode",
      hostEtcClaudeDesktop: "/Library/Managed Preferences",
    };
    installSpliceFilesIntoHome(ctx);
    seedSeatdOnPath(ctx);
    writeFileSync(join(tools, "claude"),
      `#!/bin/sh\nexec "${process.execPath}" "${bundle.wireClaudeScript}" "$@"\n`, { mode: 0o755 });
    await combinedProfile({
      ...sanitizedHostEnv(),
      HOME: home, TMPDIR: scratchRoot, NO_PROXY: "127.0.0.1,localhost",
      PATH: `${home}/.local/bin:${tools}:${dirname(Bun.which("java")!)}:/usr/bin:/bin:/usr/sbin:/sbin`,
      SPLICE_JVM_OPTS: "-Xms64m -Xmx192m -Dsplice.noSystemBrowser=1",
    });
  });

  macCase("macos.native", "default port, Applications and system-managed policies", true, async () => {
    // The system launcher deliberately requires the OS account home. A temp HOME
    // selects ~/Applications instead and cannot prove system installation.
    const zeroHome = userInfo().homedir;
    const toolsDir = join(scratchRoot, "zero-tools");
    mkdirSync(toolsDir, { recursive: true });
    writeFileSync(
      join(toolsDir, "claude"),
      `#!/bin/sh\nexec "${process.execPath}" "${bundle.wireClaudeScript}" "$@"\n`,
      { mode: 0o755 },
    );

    const realClaudeApp = "/Applications/Claude.app";
    const realSpliceApp = "/Applications/Claude (Splice).app";
    const realCodePolicyDir = "/Library/Application Support/ClaudeCode";
    const realCodePolicyFile = `${realCodePolicyDir}/managed-settings.json`;
    const realDesktopMdmDir = "/Library/Managed Preferences";
    const realDesktopMdmPlist = `${realDesktopMdmDir}/com.anthropic.claudefordesktop.plist`;

    // The VM must be clean. A pre-existing file, directory or dangling link isn't ours to remove.
    const owned = [
      realClaudeApp, realSpliceApp, "/Applications/.splice-claude-app.lock",
      ...[
        ".config/splice", ".splice", ".local/share/splice", ".local/lib/splice",
        ".local/bin/splice", ".local/bin/claude-splice", "Applications/Claude (Splice).app",
        "Applications/.splice-claude-app.lock", "Library/Application Support/claude-splice",
      ].map(path => join(zeroHome, path)),
    ];
    const exclude = [".claude", ".claude.json", ".claude-codex", ".codex", "Library/Application Support/Claude-3p"];
    for (const path of [...owned, realCodePolicyDir, realDesktopMdmPlist, ...exclude.map(p => join(zeroHome, p))]) {
      expect(lstatSync(path, { throwIfNoEntry: false }), path).toBeUndefined();
    }
    assertClosed(3096);
    const hadPreferences = existsSync(realDesktopMdmDir);
    const stopDetached = installOwnedNohup(toolsDir);
    try {
      mkdirSync(`${realClaudeApp}/Contents/MacOS`, { recursive: true });
      writeFileSync(
        `${realClaudeApp}/Contents/MacOS/Claude`,
        `#!/bin/sh\necho "$@" >> "${scratchRoot}/real-mac-desktop.log"\nexit 0\n`,
        { mode: 0o755 },
      );

      // 2. Seed real root-owned /Library/Application Support/ClaudeCode/managed-settings.json (mode 0555 dir!)
      const seedRootPolicy = Bun.spawnSync([
        "sudo",
        "/bin/sh",
        "-c",
        `mkdir -p "${realCodePolicyDir}" && ` +
          `printf '%s\\n' '{"orgMacPolicy":"keep-intact","parentSettingsBehavior":"first-wins"}' > "${realCodePolicyFile}" && ` +
          `chmod 0644 "${realCodePolicyFile}" && chmod 0555 "${realCodePolicyDir}"`,
      ]);
      expect(seedRootPolicy.exitCode, seedRootPolicy.stderr.toString()).toBe(0);

      // 3. Install Splice using piped install.sh against loopback R2 with ZERO SPLICE_CONFIG, ZERO SPLICE_STATE_DIR,
      //    ZERO SPLICE_CONTROL_PORT, ZERO SPLICE_MAC_APPLICATIONS_DIR, and ZERO -Dsplice.managedSettingsDir!
      const pureEnv: Record<string, string> = {
        HOME: zeroHome,
        USER: process.env.USER || "runner",
        LOGNAME: process.env.LOGNAME || "runner",
        PATH: `${toolsDir}:${join(zeroHome, ".local/bin")}:${dirname(process.execPath)}:${dirname(Bun.which("java")!)}:/usr/bin:/bin:/usr/sbin:/sbin`,
        TMPDIR: scratchRoot,
        NO_PROXY: "127.0.0.1,localhost",
        E2E_MAC_ZERO_KEY: "zero-override-mac-key",
        SPLICE_JVM_OPTS: "-Xms64m -Xmx192m -Dsplice.noSystemBrowser=1",
        JAVA_TOOL_OPTIONS: `-Djdk.console=java.base -Duser.home=${zeroHome} -Dsplice.seatdPinFile=${bundle.seatdPinFile}`,
      };

      const piped = await runQuiet(
        ["/bin/bash", "-c", 'cat "$1" | SPLICE_RELEASE_BASE_URL="$2" /bin/bash', "bash", bundle.installerPath, mocks.ready.latestUrl],
        { cwd: zeroHome, env: pureEnv, timeoutMs: 90_000 },
      );
      expect(piped.code).toBe(0);

      // Link external seatd on PATH (#1010) and test real `sudo` merge into `/Library/Application Support/ClaudeCode`!
      symlinkSync(join(bundle.seatdPayloadDir, "seatd"), join(toolsDir, "seatd"));
      symlinkSync(join(bundle.seatdPayloadDir, "seat"), join(toolsDir, "seat"));

      const wrapperMerge = await runQuiet(
        [join(zeroHome, ".local/bin/splice"), "desktop", "wrapper", "--install"],
        { cwd: zeroHome, env: pureEnv },
      );
      expect(wrapperMerge.code).toBe(0);
      expect(statSync(realCodePolicyFile).mode & 0o777).toBe(0o644);
      const mergedPolicy = JSON.parse(readFileSync(realCodePolicyFile, "utf8")) as Record<string, unknown>;
      expect(mergedPolicy.orgMacPolicy).toBe("keep-intact");
      expect(mergedPolicy.parentSettingsBehavior).toBe("merge");
      expect(mergedPolicy.processWrapper).toBe(join(zeroHome, ".splice/state/desktop-launch"));
      const backups = readdirSync(realCodePolicyDir).filter((n) =>
        n.startsWith("managed-settings.json.splice-backup-"),
      );
      expect(backups.length).toBe(1);

      // 4. Write default `~/.config/splice/splice.toml` (NO control_port override -> real `:3096`!)
      mkdirSync(join(zeroHome, ".config/splice"), { recursive: true });
      writeFileSync(
        join(zeroHome, ".config/splice/splice.toml"),
        [
          "[daemon]",
          "auto_update = false", "refresh_prices = false",
          "",
          "[providers.mockchat]",
          'dialect = "openai-chat"',
          `base_url = "${mocks.ready.chatBaseUrl}"`,
          'auth = { kind = "api-key", env = "E2E_MAC_ZERO_KEY" }',
          "[[providers.mockchat.models]]",
          'id = "mock-chat"',
          "context_window = 128000",
          "",
          "[heads.mockchat]",
          'provider = "mockchat"',
          "port = 3104",
          'discovery_prefix = "claude-mockchat--"',
          'pinned_model = "mock-chat"',
        ].join("\n") + "\n",
        { mode: 0o600 },
      );

      assertClosed(3096);
      const autoTurn = await runQuiet(
        [join(zeroHome, ".local/bin/claude-splice"), "-p", "zero-override macos 3096 turn"],
        { cwd: scratchRoot, env: pureEnv, timeoutMs: 60_000 },
      );
      expect(autoTurn.code).toBe(0);
      expect(autoTurn.text).toContain("Hello from the matrix mock. END");

      // Enable Desktop -> verify real `/Applications/Claude (Splice).app` when launched!
      const mgmtKey = readFileSync(join(zeroHome, ".splice/state/mgmt-key"), "utf8").trim();
      const onRes = await fetch("http://127.0.0.1:3096/api/desktop/on", {
        method: "POST",
        headers: { authorization: `Bearer ${mgmtKey}`, "content-type": "application/json" },
        body: JSON.stringify({}),
      });
      expect(onRes.ok).toBe(true);

      const launchDesktop = await runQuiet(
        [join(zeroHome, ".local/bin/splice"), "launch", "claude-desktop"],
        { cwd: zeroHome, env: pureEnv },
      );
      expect(launchDesktop.code).toBe(0);
      expect(existsSync(realSpliceApp)).toBe(true);
      expect(existsSync(join(scratchRoot, "real-mac-desktop.log"))).toBe(true);

      // Doctor reports the mode, not a private path. The actual refusal names the blocking policy.
      const seedMdm = Bun.spawnSync([
        "sudo",
        "/bin/sh",
        "-c",
        `mkdir -p "${realDesktopMdmDir}" && ` +
          `printf '%s\\n' '<?xml version="1.0" encoding="UTF-8"?><!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd"><plist version="1.0"><dict><key>allowThirdPartyInference</key><false/></dict></plist>' > "${realDesktopMdmPlist}" && ` +
          `chmod 0644 "${realDesktopMdmPlist}"`,
      ]);
      expect(seedMdm.exitCode, seedMdm.stderr.toString()).toBe(0);

      const report = join(scratchRoot, "native-doctor.json");
      const doctor = await runQuiet([join(zeroHome, ".local/bin/splice"), "doctor", "--json", "--out", report], {
        cwd: zeroHome, env: pureEnv,
      });
      const finding = doctorReport(report, doctor.code, 3096);
      finding("configuration/desktop", "ok", /managed configuration/);
      finding("tools/seatd", "ok", /installed outside splice/);
      const appMeta = join(zeroHome, "Library/Application Support/claude-splice/Claude-3p/configLibrary/_meta.json");
      const beforeRefusal = readFileSync(appMeta, "utf8");
      const mdm = await fetch("http://127.0.0.1:3096/api/desktop/on", {
        method: "POST",
        headers: { authorization: `Bearer ${mgmtKey}`, "content-type": "application/json" },
        body: JSON.stringify({}),
      });
      expect(mdm.status).toBe(409);
      const { error } = await mdm.json() as { error: string };
      expect(error).toContain(realDesktopMdmPlist);
      expect(error).toContain("a managed configuration decides");
      expect(readFileSync(appMeta, "utf8")).toBe(beforeRefusal);
      const health = await fetch("http://127.0.0.1:3096/health");
      const { pid } = await health.json() as { pid: number };
      expect(Number.isInteger(pid)).toBe(true);
      const stopped = await fetch(`http://127.0.0.1:3096/api/daemon/shutdown?standalone=${pid}`, {
        method: "POST", headers: { authorization: `Bearer ${mgmtKey}` }, redirect: "error",
      });
      expect(stopped.status).toBe(202);
      await stopDetached();
      assertClosed(3096);
      const uninst = await runQuiet([join(zeroHome, ".local/bin/splice"), "uninstall", "--all"], {
        cwd: zeroHome,
        env: pureEnv,
      });
      expect(uninst.code, uninst.text).toBe(0);
      expect(lstatSync(realSpliceApp, { throwIfNoEntry: false })).toBeUndefined();
    } finally {
      try {
        await stopDetached();
      } finally {
        for (const path of owned) rmSync(path, { recursive: true, force: true });
        // Only the fixture file and Splice's own backups may be removed with elevation.
        const policies = existsSync(realCodePolicyDir)
          ? readdirSync(realCodePolicyDir).filter(name => name === "managed-settings.json" ||
              name.startsWith("managed-settings.json.splice-backup-")).map(name => join(realCodePolicyDir, name))
          : [];
        expect(Bun.spawnSync(["sudo", "rm", "-f", realDesktopMdmPlist, ...policies]).exitCode).toBe(0);
        if (existsSync(realCodePolicyDir)) {
          expect(Bun.spawnSync(["sudo", "rmdir", realCodePolicyDir]).exitCode).toBe(0);
        }
        if (!hadPreferences && existsSync(realDesktopMdmDir)) {
          expect(Bun.spawnSync(["sudo", "rmdir", realDesktopMdmDir]).exitCode).toBe(0);
        }
      }
    }
  });
});
