// `install.sh --check` asks a release what it would change on this machine and installs nothing. The upgrade rows
// take their plan from it, so what it must never do is checked here without a machine: the script is fed to bash the
// way `curl ... | bash -s -- --check` feeds it, against a release in a folder and a stand-in `java` that records what
// it was asked.
import { expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { sha256 } from "../../src/machines/releases.ts";

const INSTALLER = join(import.meta.dir, "../../../../install.sh");
const PLAN = '{"installed":"0.9.0","latest":null,"changes":[],"waiting":[]}';

/** A java that is Java 21 when asked its version, records every other call, and answers a plan. */
const JAVA = `#!/bin/sh
case "$1" in -version) echo 'openjdk version "21.0.9" 2026-10-20' >&2; exit 0 ;; esac
echo "$*" >> "$ASKED"
for a; do last=$a; done
if [ "$last" = --json ]; then echo '${PLAN}'; else echo '  plan        nothing on this machine needs moving'; fi
`;

class Home implements Disposable {
  readonly dir = mkdtempSync(join(tmpdir(), "install-check-"));
  readonly home = join(this.dir, "home");
  readonly release = join(this.dir, "release");
  readonly asked = join(this.dir, "asked.log");

  constructor(jar: string, listed: string = jar) {
    for (const dir of [this.home, this.release, join(this.dir, "bin"), join(this.dir, "tmp")]) mkdirSync(dir, { recursive: true });
    writeFileSync(join(this.dir, "bin/java"), JAVA);
    chmodSync(join(this.dir, "bin/java"), 0o755);
    writeFileSync(join(this.release, "splice.jar"), jar);
    writeFileSync(join(this.release, "sha256sums.txt"), `${sha256(Buffer.from(listed))}  splice.jar\n`);
    writeFileSync(this.asked, "");
  }

  async check(...args: string[]): Promise<{ code: number; out: string; err: string }> {
    const child = Bun.spawn(["bash", "-s", "--", "--check", ...args], {
      stdin: Bun.file(INSTALLER),
      stdout: "pipe",
      stderr: "pipe",
      cwd: this.dir,
      env: {
        HOME: this.home,
        PATH: `${join(this.dir, "bin")}:/usr/bin:/bin`,
        TMPDIR: join(this.dir, "tmp"),
        ASKED: this.asked,
        SPLICE_RELEASE_BASE_URL: `file://${this.release}`,
        SPLICE_NONINTERACTIVE: "1",
      },
    });
    const [out, err, code] = await Promise.all([new Response(child.stdout).text(), new Response(child.stderr).text(), child.exited]);
    return { code, out, err };
  }

  [Symbol.dispose](): void {
    rmSync(this.dir, { recursive: true, force: true });
  }
}

test("--check --json prints only what the release answered, asks it with this home, and leaves nothing behind", async () => {
  using home = new Home("the release's jar");
  const ran = await home.check("--json");
  expect(ran.err).toContain(`downloading file://${home.release}/splice.jar`);
  expect(ran.code).toBe(0);
  expect(ran.out.trim()).toBe(PLAN);
  const asked = readFileSync(home.asked, "utf8").trim().split("\n");
  expect(asked).toHaveLength(1);
  expect(asked[0]).toMatch(new RegExp(`^-Duser\\.home=${home.home} -jar \\S+/splice-check\\.\\w+/splice\\.jar upgrade --check --json$`));
  // Nothing was installed and nothing is left: no share folder, no command folder, no temp copy of the jar.
  expect(readdirSync(home.home)).toEqual([]);
  expect(readdirSync(join(home.dir, "tmp"))).toEqual([]);
});

test("--check alone prints the release's own lines", async () => {
  using home = new Home("the release's jar");
  const ran = await home.check();
  expect(ran.code).toBe(0);
  expect(ran.out).toBe("  plan        nothing on this machine needs moving\n");
  expect(readFileSync(home.asked, "utf8")).toMatch(/ upgrade --check\n$/);
});

test("a jar that is not the one the release lists is never asked anything", async () => {
  using home = new Home("bytes that were swapped on the way", "the release's jar");
  const ran = await home.check("--json");
  expect(ran.code).toBe(1);
  expect(ran.err).toContain("sha256 verification FAILED for splice.jar");
  expect(ran.out).toBe("");
  expect(readFileSync(home.asked, "utf8")).toBe("");
  expect(existsSync(join(home.home, ".local"))).toBe(false);
  expect(readdirSync(join(home.dir, "tmp"))).toEqual([]);
});
