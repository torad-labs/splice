// Goal (review round 9 on PR #247, taken as a suggestion): `release publish <version> --run <id>` puts a release.yml
// run's bundle on splice.torad.ai/download only when every file sha256sums.txt names carries that workflow's build
// provenance attestation. A bundle with one file the workflow did not attest is refused before anything is uploaded.
//
// The command runs as a maintainer runs it, `bun tools/release publish 0.4.0 --run 123`. gh is GitHub's network, so a
// stand-in on its PATH plays it: `run download` hands over the bundle, and `attestation
// verify` refuses one file. The command is given R2 access that leads only to a listener in this test, whatever the
// caller's shell holds, and secret-tool is stood in for too and holds nothing: a refusal that came too late could never
// reach the real bucket, and the listener would show it.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";

const REPO = join(import.meta.dir, "..", "..", "..");

const root = mkdtempSync(join(tmpdir(), "publish-run-"));
afterAll(() => rmSync(root, { recursive: true, force: true }));

function bundle(): string {
  const dir = join(root, "bundle");
  mkdirSync(dir, { recursive: true });
  const files: Record<string, string> = {
    "splice.jar": "jar 0.4.0",
    "splice-launch": 'SPLICE_GATEWAY_VERSION="0.4.0"\n',
    "install.sh": "installer 0.4.0",
  };
  for (const [name, body] of Object.entries(files)) writeFileSync(join(dir, name), body);
  const sha = (s: string) => createHash("sha256").update(s).digest("hex");
  writeFileSync(join(dir, "sha256sums.txt"), `${Object.entries(files).map(([n, b]) => `${sha(b)}  ${n}`).join("\n")}\n`);
  return dir;
}

function standIns(unattested: string): string {
  const bin = join(root, "bin");
  mkdirSync(bin, { recursive: true });
  const gh = [
    "#!/usr/bin/env bash",
    'case "$1 $2" in',
    `  "run download") for last; do :; done; cp "$PUBLISH_RUN_BUNDLE"/* "$last"/ ;;`,
    `  "attestation verify") if [ "$(basename "$3")" = "${unattested}" ]; then echo "no attestation found" >&2; exit 1; fi ;;`,
    '  *) echo "gh stand-in: $*" >&2; exit 1 ;;',
    "esac",
  ].join("\n");
  writeFileSync(join(bin, "gh"), `${gh}\n`);
  writeFileSync(join(bin, "secret-tool"), "#!/usr/bin/env bash\nexit 1\n");
  chmodSync(join(bin, "gh"), 0o755);
  chmodSync(join(bin, "secret-tool"), 0o755);
  return bin;
}

describe("release publish --run", () => {
  // Each file in turn, the last one sha256sums.txt names included: a check that stopped at the first file would let it through.
  test.each(["splice.jar", "splice-launch", "install.sh"])("a run whose bundle has %s unattested is refused before any upload", async (unattested) => {
    const bin = standIns(unattested);
    const requests: string[] = [];
    const r2 = Bun.serve({
      port: 0,
      fetch(request) {
        requests.push(`${request.method} ${new URL(request.url).pathname}`);
        return new Response(null, { status: 500 });
      },
    });
    try {
      const run = Bun.spawn([process.execPath, "tools/release", "publish", "0.4.0", "--run", "123"], {
        cwd: REPO,
        env: {
          ...process.env,
          PATH: `${bin}:${process.env.PATH}`,
          PUBLISH_RUN_BUNDLE: bundle(),
          R2_ENDPOINT: `http://127.0.0.1:${r2.port}`,
          R2_ACCESS_KEY_ID: "test",
          R2_SECRET_ACCESS_KEY: "test",
        },
        stdin: "ignore",
        stdout: "pipe",
        stderr: "pipe",
      });
      const message = await new Response(run.stderr).text();
      expect(await run.exited).toBe(1);
      expect(message).toContain(`${unattested} has no build provenance attestation`);
      expect(message).toContain("nothing was published");
      expect(message).not.toContain("keyring");
      expect(requests).toEqual([]);
    } finally {
      r2.stop(true);
    }
  });
});
