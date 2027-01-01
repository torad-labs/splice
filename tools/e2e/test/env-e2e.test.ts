// Tier 1 Environment E2E Matrix — hermetic temp-HOME + real Bun PTY + loopback Cloudflare R2
// mock server against the real install.sh, real packaged splice.jar, real splice-launch, and
// real ManagedSettingsInstaller. Linux + macOS compatible, zero Docker overhead.
import { describe, expect, test } from "bun:test";
import {
  appendFileSync,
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
import { RIGS } from "../src/commands/conformance.ts";
import { waitForDaemonHealth } from "../src/lib/private-daemon.ts";
import { stopChild } from "../fixtures/owned-nohup.ts";
import { consoleKey } from "../src/lib/console-key.ts";
import { journey, ownsJourney } from "../src/matrix/journey-results.ts";
import {
  currentSeatdPlatform,
  runPty,
  runQuiet,
  sha256File,
  stripAnsi,
  type EnvSandbox,
} from "./env-e2e-harness.ts";
import { envSuite, pipedInstall } from "./env-e2e-suite.ts";

const suite = envSuite("splice-env-e2e-r2-");
const { newSandbox } = suite;

function assertSeatdBundleInstalled(sb: EnvSandbox): void {
  const dir = join(sb.box.share, "seatd", suite.r2.seatdVersion);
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
  const dir = join(sb.box.share, "seatd", suite.r2.seatdVersion);
  cpSync(dirname(suite.r2.fixtureProgram), dir, { recursive: true, verbatimSymlinks: true });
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
  return suite.r2.requests.filter((p) => p.includes("seatd-")).length;
}

function pinnedReceipt(): string {
  const pin = JSON.parse(readFileSync(suite.r2.seatdPinFile, "utf8")) as {
    platforms: Record<string, { sha256: string }>;
  };
  return `.archive-sha256-${pin.platforms[currentSeatdPlatform()]!.sha256.toLowerCase()}`;
}

describe.skipIf(!ownsJourney("H1a"))("Tier 1 Environment E2E Matrix", () => {
  test("H1a. file, XDG and home roots each win by selector order, and CLI and Console keys stay beside the winner", () =>
    journey("H1a", "packaged", keyLocation), 300_000);

  /** Every file under a root with its bytes, so "nothing changed" is a comparison of what a person could see. */
  function snapshot(dir: string): Record<string, string> {
    const seen: Record<string, string> = {};
    const walk = (at: string, prefix: string) => {
      if (!existsSync(at)) return;
      for (const entry of readdirSync(at, { withFileTypes: true })) {
        const rel = join(prefix, entry.name);
        if (entry.isDirectory()) {
          seen[rel + "/"] = "";
          walk(join(at, entry.name), rel);
        } else {
          seen[rel] = Bun.hash(readFileSync(join(at, entry.name))).toString();
        }
      }
    };
    walk(dir, "");
    return seen;
  }

  async function keyLocation() {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    // The harness exports E2E_MOCK_KEY. Use a different name so the head must read the store.
    const name = "H1A_API_KEY";
    const chat = RIGS["openai-chat"]!;
    const splice = join(sb.box.bin, "splice");
    type Root = "explicit" | "xdg" | "home";
    const roots: Root[] = ["explicit", "xdg", "home"];
    // Who owns each synthetic credential, and which upstream each root's provider points at.
    const owner = new Map<string, string>();
    const observed: string[] = [];
    const servers: ReturnType<typeof Bun.serve>[] = [];
    const base = sb.seedMinimalProviderTopology();
    const files: Record<Root, string> = {
      explicit: join(sb.box.dir, "explicit-root", "custom.toml"),
      xdg: sb.configFile,
      home: join(sb.box.home, ".config", "splice", "splice.toml"),
    };
    const keysOf = (root: Root) => join(dirname(files[root]), "keys.toml");
    try {
      for (const root of roots) {
        const upstream = Bun.serve({
          hostname: "127.0.0.1", port: 0,
          fetch(req) {
            if (req.method !== "POST" || !new URL(req.url).pathname.endsWith(chat.suffix)) {
              return new Response(null, { status: 404 });
            }
            const token = req.headers.get("authorization")?.replace(/^Bearer /, "") ?? "";
            observed.push(`${root}|${owner.get(token) ?? "unexpected"}`);
            return new Response(chat.stream, { headers: { "content-type": "text/event-stream" } });
          },
        });
        servers.push(upstream);
        mkdirSync(dirname(files[root]), { recursive: true });
        writeFileSync(
          files[root],
          base.replace("E2E_MOCK_KEY", name)
            .replace("http://127.0.0.1:1", upstream.url.origin)
            .replace('label = "Mock Chat"', `label = "Mock Chat ${root}"`),
        );
        chmodSync(files[root], 0o600);
      }

      const other = mkdtempSync(join(sb.box.dir, "other-"));
      const launch = mkdtempSync(join(sb.box.dir, "launch-"));
      const cli = async (args: string[], env: Record<string, string>, stdin?: string) => {
        const proc = Bun.spawn([splice, ...args], {
          cwd: other, env, stdin: stdin === undefined ? "ignore" : new Blob([stdin]),
          stdout: "pipe", stderr: "pipe",
        });
        const [out, err, code] = await Promise.all([
          new Response(proc.stdout).text(), new Response(proc.stderr).text(), proc.exited,
        ]);
        return { code, text: stripAnsi(out + err) };
      };

      // Each root first holds a credential of its own, written through the file that names it.
      for (const root of roots) {
        const decoy = crypto.randomUUID();
        owner.set(decoy, `decoy-${root}`);
        const seeded = await cli(["key", "set", name, "--stdin"], sb.env({ SPLICE_CONFIG: files[root] }), decoy);
        expect(seeded.code, seeded.text).toBe(0);
        expect(seeded.text).toContain(keysOf(root));
        expect(readFileSync(keysOf(root), "utf8").includes(decoy)).toBe(true);
      }

      // Winners are removed in order: the explicit file, then the XDG root; empty and unset selectors read alike.
      const stages: { label: string; config: string | null; xdg: string | null; winner: Root }[] = [
        { label: "explicit file", config: files.explicit, xdg: sb.configHome, winner: "explicit" },
        { label: "empty file selector", config: "", xdg: sb.configHome, winner: "xdg" },
        { label: "unset file selector", config: null, xdg: sb.configHome, winner: "xdg" },
        { label: "empty file and XDG selectors", config: "", xdg: "", winner: "home" },
        { label: "unset file and XDG selectors", config: null, xdg: null, winner: "home" },
      ];
      for (const [index, stage] of stages.entries()) {
        const where = `stage ${index + 1} (${stage.label})`;
        const env = sb.env();
        for (const [selector, value] of [["SPLICE_CONFIG", stage.config], ["XDG_CONFIG_HOME", stage.xdg]] as const) {
          if (value === null) delete env[selector];
          else env[selector] = value;
        }
        const first = crypto.randomUUID();
        const next = crypto.randomUUID();
        owner.set(first, `${index}:cli`);
        owner.set(next, `${index}:console`);
        const losers = roots.filter((root) => root !== stage.winner);
        const heldBefore = Object.fromEntries(losers.map((root) => [root, snapshot(dirname(files[root]))]));
        const workBefore = snapshot(sb.box.work);
        const credentials = [first, next, ...owner.keys()];

        const set = await cli(["key", "set", name, "--stdin"], env, first);
        expect(set.code, `${where}\n${set.text}`).toBe(0);
        expect(set.text, where).toContain(keysOf(stage.winner));
        const stored = readFileSync(keysOf(stage.winner), "utf8");
        expect(stored.includes(first), where).toBe(true);
        for (const loser of losers) expect(set.text, where).not.toContain(keysOf(loser));

        const daemon = Bun.spawn([splice, "daemon"], { cwd: launch, env, stdout: "ignore", stderr: "ignore" });
        try {
          await waitForDaemonHealth(daemon, sb.controlPort);
          const url = `http://127.0.0.1:${sb.controlPort}`;
          const management = readFileSync(join(sb.state, "mgmt-key"), "utf8").trim();
          const turn = async (label: string) => {
            observed.length = 0;
            const res = await fetch(`http://127.0.0.1:${sb.headPort}/v1/messages`, {
              method: "POST",
              headers: { authorization: `Bearer ${management}`, "content-type": "application/json" },
              body: JSON.stringify({
                model: "mock-chat", max_tokens: 64, stream: false,
                messages: [{ role: "user", content: `Check the ${label} key` }],
              }),
            });
            expect(res.status, where).toBe(200);
            const reply = await res.json() as { content: { text?: string }[] };
            expect(reply.content.some((block) => block.text === "ok"), where).toBe(true);
            // Only the winner's provider is reached, and with the credential that was just written.
            expect(observed, where).toEqual([`${stage.winner}|${index}:${label}`]);
          };
          await turn("cli");
          const key = await consoleKey(url, management);
          const headers = { authorization: `Bearer ${key}`, "content-type": "application/json" };
          const list = await fetch(url + "/api/keys", { headers });
          expect(list.status, where).toBe(200);
          type Entry = { name: string; heads: { head: string; source: string }[]; fingerprint: string };
          const { keys: rows } = await list.json() as { keys: Entry[] };
          const before = rows.find((row) => row.name === name);
          expect(before?.heads, where).toContainEqual({ head: "mockchat", source: "store" });
          expect(before?.fingerprint, where).toBeTruthy();

          const put = await fetch(url + "/api/keys/" + name, {
            method: "PUT", headers, body: JSON.stringify({ value: next }),
          });
          expect(put.status, where).toBe(200);
          const after = await put.json() as Entry;
          expect(after.heads, where).toContainEqual({ head: "mockchat", source: "store" });
          expect(after.fingerprint, where).not.toBe(before?.fingerprint);
          await turn("console");
        } finally {
          await stopChild(daemon);
        }

        const written = readFileSync(keysOf(stage.winner), "utf8");
        expect(written.includes(next), where).toBe(true);
        expect(written.includes(first), where).toBe(false);
        expect(statSync(keysOf(stage.winner)).mode & 0o777, where).toBe(0o600);
        const readBack = await cli(["key", "list"], env);
        expect(readBack.code, `${where}\n${readBack.text}`).toBe(0);
        expect(readBack.text, where).toContain(name);
        // Nothing the other roots held moved, and no key, lock or ledger landed in a working directory.
        for (const loser of losers) expect(snapshot(dirname(files[loser])), `${where}: ${loser}`).toEqual(heldBefore[loser]!);
        expect(snapshot(other), where).toEqual({});
        expect(snapshot(launch), where).toEqual({});
        expect(snapshot(sb.box.work), where).toEqual(workBefore);
        for (const output of [set.text, readBack.text]) {
          for (const credential of credentials) expect(output.includes(credential), where).toBe(false);
        }
      }
    } finally {
      for (const server of servers) server.stop(true);
    }
  }

  test("the PTY reads a prompt whose character arrives in two parts, and leaves a match of nothing unanswered", async () => {
    const run = await runPty(["bash", "-c", "printf 'Go on \\342'; sleep 0.3; printf '\\200\\224 yes? '; read -r said; echo \"said $said\""], {
      cwd: tmpdir(),
      env: {},
      steps: [{ match: "Go on \u2014 yes? ", reply: "yes\n" }],
      trailingReplies: [{ match: /^/, reply: "" }],
      timeoutMs: 10_000,
    });
    expect(run.code, run.text).toBe(0);
    expect(run.text).toContain("said yes");
  }, 20_000);

  // ── 1a. Clean piped install against Cloudflare-only R2 (/latest/) ─────────────────────────────
  test("1a. piped install.sh stays non-blocking and installs the verified runtime, verifies R2 SHA-256 without calling gh, directs to splice setup", async () => {
    const sb = await newSandbox();

    const run = await pipedInstall(sb, suite.r2, 45_000);

    expect(run.code, run.text).toBe(0);
    expect(existsSync(sb.ghLog)).toBe(false);
    expect(suite.r2.requests).toContain("/latest/sha256sums.txt");
    expect(suite.r2.requests).toContain("/latest/splice.jar");
    expect(suite.r2.requests).toContain("/latest/splice-launch");
    expect(seatdRequests()).toBe(1);
    assertSeatdBundleInstalled(sb);

    expect(run.text).not.toContain("attestation");
    expect(run.text).not.toContain("Install seatd?");
    expect(run.text).not.toContain("To add seatd later");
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
    const sb = await newSandbox();
    const opts = { cwd: sb.box.work, env: sb.env({ SPLICE_RELEASE_BASE_URL: suite.r2.latestUrl }) };
    const cli = join(sb.box.bin, "splice");
    for (const pass of ["install", "rerun"]) {
      const result = await runQuiet(["bash", suite.r2.installerCopy], opts);
      expect(result.code, pass + result.text).toBe(0);
      expect(result.text).toContain("Next:  splice setup ");
      expect(result.text).not.toContain("Next:  splice setup --update");
    }
    const setup = await runQuiet([cli, "setup"], opts);
    expect(setup.code, setup.text).toBe(1);
    expect(setup.text).toContain("No provider configured yet");
    expect(setup.text).not.toMatch(/^ +claude-splice *$/m);
    expect(setup.text).not.toContain("Everything checks out.");
    const alias = await runQuiet([cli, "remote", "add", "http://127.0.0.1:1", "--as", "claude-splice"], opts);
    expect(alias.code).not.toBe(0);
    expect(alias.text).toContain("reserved");
    writeFileSync(sb.configFile, '[remote.claude-remote]\nurl = "http://127.0.0.1:3097/door"\n');
    const remote = await runQuiet([cli, "setup", "--next"], opts);
    expect(remote.code, remote.text).toBe(0);
    expect(remote.text).toMatch(/^splice remote$/m);
    sb.seedMinimalProviderTopology();
    const existing = await runQuiet([cli, "setup", "--next"], opts);
    expect(existing.code, existing.text).toBe(0);
    expect(existing.text).toMatch(/^splice setup --update$/m);
    writeFileSync(sb.configFile, '[providers.claude]\ndialect = "anthropic-passthrough"\nbase_url = "https://api.anthropic.com"\nauth = { kind = "client" }\n');
    const login = await runQuiet([cli, "login", "claude"], opts);
    expect(login.code, login.text).not.toBe(0);
    expect(login.text).toContain("splice login --no-browser");
    expect(login.text).not.toContain("IOException");
  }, 120_000);

  // ── 1b. Interactive TTY install.sh installing full seatd bundle ───────────────────────────────
  test("1b. interactive bash install.sh verifies R2 SHA-256 without calling gh and installs full seatd bundle + bin links", async () => {
    const sb = await newSandbox();

    const run = await runPty(["bash", suite.r2.installerCopy], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_RELEASE_BASE_URL: suite.r2.versionUrl }),
      timeoutMs: 45_000,
    });

    expect(run.code, run.text).toBe(0);
    expect(existsSync(sb.ghLog)).toBe(false);
    expect(suite.r2.requests).toContain(`/v${suite.r2.gatewayVersion}/${suite.r2.seatdAsset}`);
    assertSeatdBundleInstalled(sb);
    const consent = readFileSync(join(sb.state, "seatd.json"), "utf8");
    expect(consent).toContain("opted_in");
  }, 60_000);

  // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
  test("a reinstall recognizes a home-relative SPLICE_CONFIG before offering a restart", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    const selected = join(sb.box.home, "chosen.toml");
    const original = "[daemon]\ncontrol_port = 42413\n";
    writeFileSync(selected, original);
    const prompt = "restart the running splice daemon onto the new build now?";
    const run = await runPty(["bash", suite.r2.installerCopy], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_CONFIG: "~/chosen.toml", SPLICE_RELEASE_BASE_URL: suite.r2.versionUrl }),
      steps: [{ match: prompt, reply: "n\n" }],
      timeoutMs: 45_000,
    });
    expect(run.code, run.text).toBe(0);
    expect(run.text).toContain(prompt);
    expect(readFileSync(selected, "utf8")).toBe(original);
    expect(existsSync(sb.configFile)).toBe(false);
  }, 60_000);

  // ── 2. splice desktop on: missing seatd -> prompted -> installed -> Desktop enabled -> managed policy ─
  // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
  test("2. splice desktop on installs missing seatd from loopback R2, enables Desktop, and merges managed policy via sudo", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    sb.makeManagedDirReadOnly();
    await sb.startDaemon();

    const run = await runPty([join(sb.box.bin, "splice"), "desktop", "on"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      steps: [
        { match: "Choose [1-3] (default 1): ", reply: "1\n" },
      ],
      timeoutMs: 45_000,
    });

    expect(run.code, run.text).toBe(0);
    expect(run.text).not.toContain("Skip for now");
    expect(run.text).toContain("Claude (Splice) gateway mode is on");
    expect(suite.r2.requests).toContain(`/v${suite.r2.gatewayVersion}/${suite.r2.seatdAsset}`);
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
  // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
  test("3. upgrading a 0.6.4 multi-head install preserves splice.toml byte-for-byte, keeps rollback copy, directs to setup --update", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile, { previousVersion: suite.r2.previousVersion });
    const beforeToml = await sb.seedMultiHead064Topology();
    // The previous release is another build than the one being installed. A jar still opens with bytes after its end.
    const previousJar = join(sb.box.share, "releases", suite.r2.previousVersion, "splice.jar");
    appendFileSync(previousJar, "the previous release\n");
    const previousSha = await sha256File(previousJar);
    expect(previousSha).not.toBe(await sha256File(suite.artifacts.jarPath));
    // Simulate a 0.6.4 user who already had `claude` wrapped onto splice-launch alongside custom heads.
    Bun.spawnSync(["ln", "-sfn", join(sb.box.share, "splice-launch"), join(sb.box.bin, "claude")]);

    const run = await pipedInstall(sb, suite.r2, 45_000);

    expect(run.code, run.text).toBe(0);
    expect(readFileSync(sb.configFile, "utf8")).toBe(beforeToml);

    const releasesDir = join(sb.box.share, "releases");
    expect(await sha256File(previousJar), "the rollback copy is no longer the previous release's jar").toBe(previousSha);
    expect(readlinkSync(join(releasesDir, "previous"))).toBe(suite.r2.previousVersion);
    expect(readlinkSync(join(releasesDir, "current"))).toBe(suite.r2.gatewayVersion);

    for (const cmd of ["splice", "claudex", "claude-grok", "claude"]) {
      expect(existsSync(join(sb.box.bin, cmd)), `missing wrapper ${cmd}`).toBe(true);
    }

    expect(run.text).toContain("Next:  splice setup --update");
    expect(run.text).not.toContain("Next:  splice setup     #");
  }, 60_000);

  // ── 4. Managed policy non-destructive merge preserves org keys + creates backup ───────────────
  test("4. splice desktop wrapper --install preserves existing orgPolicyKey, writes backup, sets merge + processWrapper (0644)", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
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
    // The stand-in sudo opened the organization's directory for its command only.
    expect(statSync(sb.managedDir).mode & 0o777).toBe(0o555);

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

  // ── 5. Side-by-side Desktop launch without seatd ────────
  test("5. splice launch claude-desktop without seatd opens and names what is off", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    sb.installStubDesktopBinary();

    await sb.startDaemon();
    const run = await runQuiet([join(sb.box.bin, "splice"), "launch", "claude-desktop"], {
      cwd: sb.box.work,
      env: sb.env(),
    });
    expect(run.code, run.text).toBe(0);
    expect(run.text).toContain("Without seatd");
    expect(existsSync(sb.desktopLaunchLog)).toBe(true);
    expect(suite.r2.requests.some((p) => p.includes("seatd-"))).toBe(false);
  }, 45_000);

  // ── 6. Upgrade declining Claude Desktop and seatd leaves terminal heads/config intact ─────────
  test("6. splice setup --update declining seatd exits 0, downloads no seatd, keeps heads/config intact", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    const beforeToml = await sb.seedMultiHead064Topology();
    sb.installStubDesktopBinary();

    // Reproduce the existing wrappers without invoking the new installer's runtime step.
    for (const head of ["claudex", "claude-grok"]) {
      symlinkSync(join(sb.box.share, "splice-launch"), join(sb.box.bin, head));
    }

    const run = await runQuiet([join(sb.box.bin, "splice"), "setup", "--update"], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_SEATD: "no" }),
    });
    expect(run.code, run.text).toBe(0);
    expect(run.text).toContain("Without seatd");
    expect(readFileSync(join(sb.state, "seatd.json"), "utf8")).toContain("declined");
    expect(suite.r2.requests.some((p) => p.includes("seatd-"))).toBe(false);
    expect(existsSync(join(sb.box.share, "seatd"))).toBe(false);
    expect(readFileSync(sb.configFile, "utf8")).toBe(beforeToml);
    expect(existsSync(join(sb.box.bin, "claudex"))).toBe(true);
    expect(existsSync(join(sb.box.bin, "claude-grok"))).toBe(true);
  }, 60_000);

  // ── 7a. Corrupt seatd SHA-256 on loopback R2 -> clean rejection, recovery menu, retry heals ───
  test("7a. corrupt seatd SHA-256 rejects cleanly with a choice to retry, skip or stop, no partial files, and heals on Retry", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    await sb.startDaemon();

    // First: corrupt download + Cancel leaves zero partial or staging files.
    suite.r2.corruptSeatd = true;
    const cancelled = await runPty([join(sb.box.bin, "splice"), "desktop", "on"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      steps: [
        { match: "Choose [1-3] (default 1): ", reply: "1\n" },
        { match: "Choose [1-3] (default 1): ", reply: "3\n" },
      ],
      timeoutMs: 45_000,
    });

    expect(cancelled.code, cancelled.text).toBe(1);
    expect(cancelled.text.toLowerCase()).toContain("checksum");
    expect(cancelled.text).toContain("[1] Try again");
    expect(cancelled.text).toContain("[2] Go on without seatd");
    expect(cancelled.text).toContain("[3] Stop");
    expect(existsSync(join(sb.box.share, "seatd", suite.r2.seatdVersion))).toBe(false);
    const seatdRoot = join(sb.box.share, "seatd");
    if (existsSync(seatdRoot)) {
      const leftover = readdirSync(seatdRoot).filter((name) => name.startsWith(".staging-"));
      expect(leftover).toEqual([]);
    }

    // Second: corrupt download -> heal server -> pick [1] Retry -> succeeds and enables Desktop!
    suite.r2.corruptSeatd = true;
    const healed = await runPty([join(sb.box.bin, "splice"), "desktop", "on", "--yes"], {
      cwd: sb.box.work,
      env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      steps: [
        { match: "Choose [1-3] (default 1): ", reply: "1\n" },
        {
          match: "Choose [1-3] (default 1): ",
          onMatch: () => {
            suite.r2.corruptSeatd = false;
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
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    sb.seedMinimalProviderTopology();

    // Pre-install seatd via loopback R2 so `desktop on` reaches the daemon MDM check directly.
    const seatdRun = await runPty([join(sb.box.bin, "splice"), "install-seatd"], {
      cwd: sb.box.work,
      env: sb.env(),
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
});

describe.skipIf(!ownsJourney("H1a.recut"))("Seatd recut and doctor", () => {
  // ── 8. A recut of the SAME version: the route a person actually has from a published 0.7.0 ────
  test("8. a same-version recut reaches a consented seatd through install.sh only, after verification, and a failure or repeat changes nothing more", () => journey("H1a.recut", "packaged", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    const program = seedPublishedSeatd(sb);
    expect(seatdOutput(program)).toBe("published");

    // The fixture updater compares only versions, and this one is already installed: the recut is
    // not reachable that way, and seatd stays as it was (with zero calls to gh).
    const upgrade = await runQuiet([join(sb.box.bin, "splice"), "upgrade", "--to", `v${suite.r2.gatewayVersion}`], {
      cwd: sb.box.work,
      env: sb.env({ SPLICE_RELEASE_BASE_URL: suite.r2.versionUrl }),
    });
    expect(upgrade.code, upgrade.text).toBe(0);
    expect(existsSync(sb.ghLog)).toBe(false);
    expect(upgrade.text).toContain(`${suite.r2.gatewayVersion} is already installed`);
    expect(seatdRequests()).toBe(0);
    expect(seatdOutput(program)).toBe("published");

    // A bad refresh keeps the old runtime and does not hold back Splice.
    suite.r2.corruptSeatd = true;
    const failed = await pipedInstall(sb, suite.r2);
    expect(failed.code, failed.text).toBe(0);
    expect(failed.text).toContain("The existing seatd is still installed");
    expect(failed.text.toLowerCase()).toContain("checksum");
    expect(failed.text).toContain("splice setup --update");
    expect(seatdRequests()).toBe(1);
    expect(seatdOutput(program)).toBe("published");
    expect(existsSync(join(sb.box.share, "seatd", suite.r2.seatdVersion, pinnedReceipt()))).toBe(false);
    expect(readdirSync(join(sb.box.share, "seatd")).filter((n) => n.startsWith(".staging-"))).toEqual([]);

    // The same command with a good archive: the candidate jar is verified first, then seatd is replaced with no
    // question, the old bundle kept for rollback.
    suite.r2.corruptSeatd = false;
    suite.r2.resetRequests();
    const refreshed = await pipedInstall(sb, suite.r2);
    expect(refreshed.code, refreshed.text).toBe(0);
    expect(refreshed.text).not.toContain("Install seatd?");
    const verified = refreshed.text.indexOf("verifying sha256");
    const installedSeatd = refreshed.text.indexOf(`Installed seatd ${suite.r2.seatdVersion}`);
    expect(verified).toBeGreaterThanOrEqual(0);
    expect(installedSeatd).toBeGreaterThan(verified);
    expect(seatdRequests()).toBe(1);
    expect(seatdOutput(program)).toBe(`${suite.r2.seatdVersion} ${currentSeatdPlatform()}`);
    assertSeatdBundleInstalled(sb);
    expect(existsSync(join(sb.box.share, "seatd", suite.r2.seatdVersion, pinnedReceipt()))).toBe(true);
    const saved = readdirSync(join(sb.box.share, "seatd", ".rollback"));
    expect(saved.length).toBe(1);
    expect(seatdOutput(join(sb.box.share, "seatd", ".rollback", saved[0]!, "seatd"))).toBe("published");
    expect(readFileSync(join(sb.state, "seatd.json"), "utf8")).toContain("opted_in");

    // The shell installer re-fetches Splice artifacts, but no seatd archive should be requested again.
    suite.r2.resetRequests();
    const again = await pipedInstall(sb, suite.r2);
    expect(again.code, again.text).toBe(0);
    expect(seatdRequests()).toBe(0);
    expect(readdirSync(join(sb.box.share, "seatd", ".rollback")).length).toBe(1);
    expect(seatdOutput(program)).toBe(`${suite.r2.seatdVersion} ${currentSeatdPlatform()}`);
  }), 360_000);

  // ── 8b. Someone who never took seatd is not given it by a recut ───────────────────────────────
  test("8b. re-running install.sh over a same-version install does not fetch seatd for someone who never took it", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    const program = seedPublishedSeatd(sb);
    writeFileSync(join(sb.state, "seatd.json"), '{"choice":"declined"}\n');

    const run = await pipedInstall(sb, suite.r2);
    expect(run.code, run.text).toBe(0);
    expect(run.text).toContain("you said no earlier");
    expect(seatdRequests()).toBe(0);
    expect(seatdOutput(program)).toBe("published");
    expect(readFileSync(join(sb.state, "seatd.json"), "utf8")).toContain("declined");
  }, 150_000);

  // ── 9. A missing or older seatd is a warning ────────────
  test("9. splice doctor warns about missing and older seatd", async () => {
    const sb = await newSandbox();
    sb.seedInstalled(suite.artifacts.jarPath, suite.artifacts.shimFile);
    sb.seedMinimalProviderTopology();
    const seatdRow = async () => {
      const report = join(sb.box.work, "doctor.json");
      const run = await runQuiet([join(sb.box.bin, "splice"), "doctor", "--json", "--out", report], {
        cwd: sb.box.work,
        env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
      });
      const { checks } = JSON.parse(readFileSync(report, "utf8")) as {
        checks: { id: string; status: string; detail: string; fix?: string }[];
      };
      rmSync(report);
      return { code: run.code, row: checks.find((check) => check.id === "tools/seatd") };
    };

    const missing = await seatdRow();
    expect(missing.code).toBe(0);
    expect(missing.row?.status).toBe("warn");
    expect(missing.row?.detail).toContain("not installed");
    expect(missing.row?.fix).toContain("splice setup --update");

    const older = join(sb.box.share, "seatd", "0.0.9");
    cpSync(dirname(suite.r2.fixtureProgram), older, { recursive: true, verbatimSymlinks: true });
    const outdated = await seatdRow();
    expect(outdated.code).toBe(0);
    expect(outdated.row?.status).toBe("warn");
    expect(outdated.row?.detail).toContain("an older copy of splice's (0.0.9)");
    expect(seatdRequests()).toBe(0);
  }, 150_000);
});
