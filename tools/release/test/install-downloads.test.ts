// Goal (Oct 31: the download does not belong on GitHub, and Cloudflare suits it better, at
// splice.torad.ai/download): someone who runs install.sh gets every file of the
// release from splice.torad.ai/download, never from github.com.
// A default install takes the newest stable from /latest, a pinned SPLICE_VERSION takes that version's own folder,
// and a prebuilt jar with no launcher beside it fetches the launcher of its own release from that release's folder.
// A release that lists a jar for the machine's platform is installed from that jar (it carries only that platform's
// native code-mode host where splice.jar carries all four); the sums are read first, since they say which jars a release has.
//
// The network is faked the way `release accept` fakes it: a `curl` that serves the release's files by name and logs
// every URL, so the URLs are the assertion. The release is synthetic, as in install-provenance.test.ts.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, copyFileSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { fakeNetwork, makeSandbox, platformJar, runInstall, sandboxEnv } from "../src/lib/sandbox.ts";

const { repoRoot } = layout();
const HOST = "https://splice.torad.ai/download";
const cleanup: string[] = [];
afterAll(() => {
  for (const dir of cleanup) rmSync(dir, { recursive: true, force: true });
});

const JAR = "synthetic splice jar bytes\n";
const SHIM = '#!/usr/bin/env node\n// synthetic splice-launch\nconst SPLICE_SHIM_VERSION = "shim-test";\nconst SPLICE_GATEWAY_VERSION = "9.9.9";\n';
const sha = (text: string) => createHash("sha256").update(text).digest("hex");
/** Whether a logged URL asks github.com or a host under it. The host is compared: the name can stand anywhere in a URL. */
const onGithub = (url: string) => {
  const host = new URL(url).hostname;
  return host === "github.com" || host.endsWith(".github.com");
};

function exe(path: string, body: string) {
  writeFileSync(path, body);
  chmodSync(path, 0o755);
}

/** The release the fake curl serves: the jar, its launcher, their sums, and the installer itself. */
function release(): string {
  const dir = mkdtempSync(join(tmpdir(), "install-downloads-release-"));
  cleanup.push(dir);
  writeFileSync(join(dir, "splice.jar"), JAR);
  writeFileSync(join(dir, "splice-launch"), SHIM);
  writeFileSync(join(dir, "sha256sums.txt"), `${sha(JAR)}  splice.jar\n${sha(SHIM)}  splice-launch\n`);
  copyFileSync(join(repoRoot, "install.sh"), join(dir, "install.sh"));
  return dir;
}

/** A release that also lists a jar for each platform an installer runs on. */
function perPlatformRelease(): string {
  const dir = release();
  const names = ["splice-linux-amd64.jar", "splice-linux-aarch64.jar", "splice-darwin-aarch64.jar"];
  for (const name of names) writeFileSync(join(dir, name), JAR);
  const lines = names.map((name) => `${sha(JAR)}  ${name}\n`).join("");
  writeFileSync(join(dir, "sha256sums.txt"), `${sha(JAR)}  splice.jar\n${lines}${sha(SHIM)}  splice-launch\n`);
  return dir;
}

/** java, node and claude as the installer needs them, ahead of the machine's own. */
function fakes(): string {
  const dir = mkdtempSync(join(tmpdir(), "install-downloads-fakes-"));
  cleanup.push(dir);
  exe(join(dir, "java"), `#!/usr/bin/env bash
case "$*" in
  -version) echo 'openjdk version "21.0.4" 2024-07-16' >&2 ;;
  *" shim-version") echo shim-test ;;
  *" version") echo "splice 9.9.9" ;;
  *" install --all") mkdir -p "$SPLICE_BIN_DIR" && ln -sfn "$SPLICE_JAR" "$SPLICE_BIN_DIR/splice" ;;
  *" offer-seatd-pipe --show")
    echo "Companion explanation from the jar"
    echo "To add seatd-pipe later, run: splice setup --update" ;;
  *" offer-seatd-pipe")
    [ -e "$SPLICE_BIN_DIR/splice" ] || exit 1
    printf "Install seatd-pipe? [y/N] "
    read -r answer
    case "$answer" in
      y) echo "seatd-pipe installed" ;;
      *) echo "To add seatd-pipe later, run: splice setup --update" ;;
    esac ;;
  *) : ;;
esac
`);
  exe(join(dir, "node"), "#!/usr/bin/env bash\n[ \"$1\" = -v ] && echo v24.0.0\nexit 0\n");
  exe(join(dir, "claude"), "#!/usr/bin/env bash\nexit 0\n");
  return dir;
}

// These inputs are immutable: each install gets the same synthetic release bytes and fake executables.
// Version selection remains an environment input, and each run still has its own sandbox and logs.
const ASSETS = release();
const FAKE_TOOLS = fakes();
const NETWORK = fakeNetwork();
cleanup.push(NETWORK.dir);

/** One install with the fake network; the URLs curl was asked for, in order. */
function install(env: Record<string, string>, assets: string = ASSETS): { urls: string[]; output: string; ok: boolean } {
  const box = makeSandbox("install-downloads-");
  cleanup.push(box.dir);
  const curlLog = join(box.dir, "curl.log");
  const ghLog = join(box.dir, "gh.log");
  const result = runInstall(assets, box, installEnv(box, assets, curlLog, ghLog, env));
  const urls = existsSync(curlLog) ? readFileSync(curlLog, "utf8").split("\n").filter(Boolean) : [];
  return { urls, output: result.output, ok: result.ok };
}

function installEnv(box: ReturnType<typeof makeSandbox>, assets: string, curlLog: string, ghLog: string, env = {}) {
  return {
    ...sandboxEnv(box),
    SPLICE_FAKE_RELEASE_ASSETS: assets,
    SPLICE_FAKE_CURL_LOG: curlLog,
    SPLICE_FAKE_GH_LOG: ghLog,
    SPLICE_RELEASE_BASE_URL: "",
    PATH: `${NETWORK.dir}:${FAKE_TOOLS}:${box.bin}:${Bun.env.PATH ?? ""}`,
    ...env,
  };
}

describe("install.sh keeps the companion optional", () => {
  test("a piped script never offers the companion and says how to add it later", () => {
    const run = install({});
    expect(run.ok, run.output).toBe(true);
    expect(run.output).not.toContain("Install seatd-pipe?");
    expect(run.output).toContain("Companion explanation from the jar");
    expect(run.output).toContain("To add seatd-pipe later, run: splice setup --update");
    expect(run.urls.some((url) => url.includes("/seatd-pipe-"))).toBe(false);
  });

  test.each([
    ["n", "To add seatd-pipe later, run: splice setup --update"],
    ["y", "seatd-pipe installed"],
    ["", "To add seatd-pipe later, run: splice setup --update"],
  ])("a terminal user who answers '%s' gets the corresponding outcome", async (answer, outcome) => {
    const box = makeSandbox("install-downloads-tty-");
    cleanup.push(box.dir);
    const curlLog = join(box.dir, "curl.log");
    let output = "";
    let sent = false;
    const proc = Bun.spawn(["bash", join(ASSETS, "install.sh")], {
      cwd: box.work,
      env: { ...Bun.env, ...installEnv(box, ASSETS, curlLog, join(box.dir, "gh.log")) },
      terminal: {
        data(terminal, bytes) {
          output += Buffer.from(bytes).toString();
          if (!sent && output.includes("Install seatd-pipe? [y/N] ")) {
            sent = true;
            terminal.write(answer + "\n");
          }
        },
      },
    });
    try {
      expect(await proc.exited, output).toBe(0);
      expect(output).toContain("Install seatd-pipe?");
      expect(output).toContain(outcome);
      expect(readFileSync(curlLog, "utf8")).not.toContain("/seatd-pipe-");
    } finally {
      proc.terminal?.close();
    }
  });

  test("a script piped into bash skips the offer even with terminal output", async () => {
    const box = makeSandbox("install-downloads-pipe-");
    cleanup.push(box.dir);
    const curlLog = join(box.dir, "curl.log");
    let output = "";
    const proc = Bun.spawn(["bash", "-c", 'cat "$1" | bash', "bash", join(ASSETS, "install.sh")], {
      cwd: box.work,
      env: { ...Bun.env, ...installEnv(box, ASSETS, curlLog, join(box.dir, "gh.log")) },
      terminal: { data(_terminal, bytes) { output += Buffer.from(bytes).toString(); } },
    });
    try {
      expect(await proc.exited, output).toBe(0);
      expect(output).not.toContain("Install seatd-pipe?");
      expect(output).toContain("To add seatd-pipe later, run: splice setup --update");
      expect(readFileSync(curlLog, "utf8")).not.toContain("/seatd-pipe-");
    } finally {
      proc.terminal?.close();
    }
  });
});

describe("install.sh downloads from splice.torad.ai", () => {
  test("a default install takes the newest stable release from /latest", () => {
    const run = install({});
    expect(run.ok, run.output).toBe(true);
    expect(run.urls).toEqual([`${HOST}/latest/sha256sums.txt`, `${HOST}/latest/splice.jar`, `${HOST}/latest/splice-launch`]);
  });

  test("a release that lists this platform's jar is installed from it, not from the jar of all four", () => {
    const run = install({}, perPlatformRelease());
    expect(run.ok, run.output).toBe(true);
    const jar = platformJar() ?? "splice.jar";
    expect(run.urls).toEqual([`${HOST}/latest/sha256sums.txt`, `${HOST}/latest/${jar}`, `${HOST}/latest/splice-launch`]);
  });

  test("a pinned stable SPLICE_VERSION takes every file from that version's folder", () => {
    const pinned = "v9.9.9";
    const run = install({ SPLICE_VERSION: pinned });
    expect(run.ok, run.output).toBe(true);
    expect(run.urls).toEqual([`${HOST}/${pinned}/sha256sums.txt`, `${HOST}/${pinned}/splice.jar`, `${HOST}/${pinned}/splice-launch`]);
  });

  test("a pinned prerelease SPLICE_VERSION takes every file from that version's folder", () => {
    const pinned = "v9.8.7-beta.6";
    const run = install({ SPLICE_VERSION: pinned });
    expect(run.ok, run.output).toBe(true);
    expect(run.urls).toEqual([`${HOST}/${pinned}/sha256sums.txt`, `${HOST}/${pinned}/splice.jar`, `${HOST}/${pinned}/splice-launch`]);
  });

  test("a prebuilt jar with no launcher beside it fetches its own release's launcher", () => {
    const lone = mkdtempSync(join(tmpdir(), "install-downloads-lone-"));
    cleanup.push(lone);
    writeFileSync(join(lone, "splice.jar"), JAR);
    const run = install({ SPLICE_JAR: join(lone, "splice.jar") });
    expect(run.ok, run.output).toBe(true);
    expect(run.urls).toEqual([`${HOST}/v9.9.9/sha256sums.txt`, `${HOST}/v9.9.9/splice-launch`]);
  });

  test("a default install asks github.com for nothing", () => {
    const run = install({});
    expect(run.urls.filter(onGithub)).toEqual([]);
  });

  test("a pinned install asks github.com for nothing", () => {
    const run = install({ SPLICE_VERSION: "v9.9.9" });
    expect(run.urls.filter(onGithub)).toEqual([]);
  });
});
