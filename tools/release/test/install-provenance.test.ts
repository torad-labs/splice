// install.sh in release mode, against an https-style (non file://) release base served on loopback:
// runtime installs verify exclusively against sha256sums.txt + jar version/shim pairing, never calling
// `gh` (neither `gh auth status` nor `gh attestation verify`) even when `gh` is installed and signed in
// on PATH or when `gh attestation verify` would fail/time out on a corporate network, while refusing
// any missing or mismatched SHA-256 checksum.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";

const { repoRoot } = layout();
const workspaces: string[] = [];
afterAll(() => {
  for (const dir of workspaces) rmSync(dir, { recursive: true, force: true });
});

// install.sh takes its own directory as a checkout when settings.gradle.kts sits next to it, and
// then builds from source. Release mode is the mode under test, so it runs from a copy outside
// the repo, the way `curl … | bash` runs it.
const scriptDir = mkdtempSync(join(tmpdir(), "install-provenance-script-"));
workspaces.push(scriptDir);
const INSTALLER = join(scriptDir, "install.sh");
writeFileSync(INSTALLER, readFileSync(join(repoRoot, "install.sh")));

// The real tools install.sh calls in release mode. A missing one fails the setup loudly.
const TOOLS = [
  "bash", "env", "sh", "uname", "curl", "sha256sum", "awk", "grep", "sed", "mktemp", "cp", "mv", "rm",
  "ln", "readlink", "install", "chmod", "mkdir", "dirname", "cat", "head", "tr", "printf", "perl", "mkfifo", "cmp",
];

const TOOL_FARM = mkdtempSync(join(tmpdir(), "install-provenance-tools-"));
workspaces.push(TOOL_FARM);
for (const tool of TOOLS) {
  const real = Bun.which(tool);
  if (!real) throw new Error(`the installer test needs ${tool} on PATH`);
  symlinkSync(real, join(TOOL_FARM, tool));
}

const JAR = "synthetic splice jar bytes\n";
const SHIM = '#!/bin/sh\n# synthetic splice-launch\nSPLICE_SHIM_VERSION="shim-test"\nSPLICE_GATEWAY_VERSION="9.9.9"\n';
const sha = (text: string) => createHash("sha256").update(text).digest("hex");

function exe(path: string, body: string) {
  writeFileSync(path, body);
  chmodSync(path, 0o755);
}

type Gh = "absent" | "signed-out" | "signed-in";

function sandbox(gh: Gh) {
  const dir = mkdtempSync(join(tmpdir(), "install-provenance-"));
  workspaces.push(dir);
  const bin = join(dir, "path");
  mkdirSync(bin);
  const share = join(dir, "share");
  const binDir = join(dir, "bin");
  exe(join(bin, "java"), `#!/usr/bin/env bash
case "$*" in
  -version) echo 'openjdk version "21.0.4" 2024-07-16' >&2 ;;
  *" shim-version") echo shim-test ;;
  *" setup --next") echo "splice setup" ;;
  *" version") echo "splice 9.9.9" ;;
  *" install --all") mkdir -p "$SPLICE_BIN_DIR" && ln -sfn "$SPLICE_JAR" "$SPLICE_BIN_DIR/splice" ;;
  *) : ;;
esac
`);
  exe(join(bin, "claude"), "#!/usr/bin/env bash\nexit 0\n");
  const ghLog = join(dir, "gh.log");
  if (gh !== "absent") {
    // Simulate a corporate network where `gh auth status` succeeds when signed in, while
    // `gh attestation verify` blackholes/fails on Azure blob storage. `install.sh` must never call `gh`.
    exe(join(bin, "gh"), `#!/usr/bin/env bash
echo "$*" >> ${JSON.stringify(ghLog)}
case "$1 $2" in
  "auth status") ${gh === "signed-in" ? "exit 0" : 'echo "You are not logged into any GitHub hosts." >&2; exit 1'} ;;
  "attestation verify") echo "dial tcp: i/o timeout" >&2; exit 1 ;;
esac
exit 1
`);
  }
  return { dir, bin, share, binDir, ghLog };
}

function release(sums = `${sha(JAR)}  splice.jar\n${sha(SHIM)}  splice-launch\n`) {
  const files: Record<string, string> = { "splice.jar": JAR, "splice-launch": SHIM, "sha256sums.txt": sums };
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch(req) {
      const name = new URL(req.url).pathname.slice(1);
      return name in files ? new Response(files[name]) : new Response("not found", { status: 404 });
    },
  });
  return { base: `http://127.0.0.1:${server.port}`, stop: () => server.stop(true) };
}

async function install(gh: Gh, options: { sums?: string; binOnPath?: boolean } = {}) {
  const box = sandbox(gh);
  const rel = release(options.sums);
  try {
    const proc = Bun.spawn(["bash", INSTALLER], {
      cwd: box.dir,
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
      env: {
        PATH: options.binOnPath ? `${box.binDir}:${box.bin}:${TOOL_FARM}` : `${box.bin}:${TOOL_FARM}`,
        HOME: box.dir,
        SPLICE_SHARE_DIR: box.share,
        SPLICE_BIN_DIR: box.binDir,
        SPLICE_RELEASE_BASE_URL: rel.base,
      },
    });
    const [out, err, code] = await Promise.all([
      new Response(proc.stdout).text(),
      new Response(proc.stderr).text(),
      proc.exited,
    ]);
    const ghCalls = existsSync(box.ghLog) ? readFileSync(box.ghLog, "utf8") : "";
    return { code, out: out + err, ghCalls, jar: join(box.share, "splice.jar"), shim: join(box.share, "splice-launch") };
  } finally {
    rel.stop();
  }
}

describe("install.sh SHA-256 verification without runtime gh calls", () => {
  for (const gh of ["absent", "signed-out", "signed-in"] as const) {
    test(`installs cleanly on sha256sums.txt match and never calls gh (${gh})`, async () => {
      const r = await install(gh);
      expect(r.code).toBe(0);
      expect(r.ghCalls).toBe("");
      expect(readFileSync(r.jar, "utf8")).toBe(JAR);
      expect(readFileSync(r.shim, "utf8")).toBe(SHIM);
      expect(r.out).not.toContain("attestation");
      expect(r.out).not.toContain("build provenance");
    });
  }

  for (const binOnPath of [false, true]) {
    test(`first-time instructions direct to splice setup with install bin on PATH: ${binOnPath}`, async () => {
      const r = await install("absent", { binOnPath });
      expect(r.code).toBe(0);
      expect(r.out).toContain("splice setup");
      expect(r.out).not.toContain("openrouter");
      if (!binOnPath) expect(r.out).toContain("to your PATH");
    });
  }

  for (const gh of ["absent", "signed-out", "signed-in"] as const) {
    test(`a tampered sha256sums.txt refuses without calling gh (${gh})`, async () => {
      const r = await install(gh, { sums: `${sha("other bytes")}  splice.jar\n${sha(SHIM)}  splice-launch\n` });
      expect(r.code).not.toBe(0);
      expect(r.ghCalls).toBe("");
      expect(r.out).toContain("sha256 verification FAILED for splice.jar");
      expect(existsSync(r.jar)).toBe(false);
    });
  }

  test("a missing entry in sha256sums.txt refuses and installs nothing", async () => {
    const r = await install("signed-in", { sums: `${sha(JAR)}  splice.jar\n` });
    expect(r.code).not.toBe(0);
    expect(r.ghCalls).toBe("");
    expect(existsSync(r.jar)).toBe(false);
  });
});
