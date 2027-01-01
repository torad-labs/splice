// The packaged artifacts, loopback R2 and sandboxes of one environment suite. Each suite that calls it has its own
// server, scratch folder and list of sandboxes, and its own hooks, so a failure in one leaves nothing behind for another.
import { afterAll, afterEach, beforeAll } from "bun:test";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createEnvSandbox, packagedArtifacts, runPty, startLoopbackR2, type EnvSandbox, type LoopbackR2 } from "./env-e2e-harness.ts";

export interface EnvSuite {
  /** Set before the first test runs. */
  r2: LoopbackR2;
  artifacts: ReturnType<typeof packagedArtifacts>;
  /** A sandbox that is cleaned up after the test, over a server with nothing asked of it yet. */
  newSandbox(): Promise<EnvSandbox>;
}

/** `curl ... | bash`, the way the README installs and re-installs: nothing can be asked, every file is verified. */
export function pipedInstall(sb: EnvSandbox, r2: LoopbackR2, timeoutMs = 90_000) {
  return runPty(["bash", "-c", 'cat "$1" | bash', "bash", r2.installerCopy], {
    cwd: sb.box.work,
    env: sb.env({ SPLICE_RELEASE_BASE_URL: r2.latestUrl }),
    timeoutMs,
  });
}

export function envSuite(scratchPrefix: string): EnvSuite {
  let scratchRoot = "";
  const sandboxes: EnvSandbox[] = [];
  const suite: EnvSuite = {
    async newSandbox() {
      const sb = await createEnvSandbox(suite.r2);
      sandboxes.push(sb);
      suite.r2.corruptSeatd = false;
      suite.r2.resetRequests();
      return sb;
    },
  } as EnvSuite;

  beforeAll(async () => {
    suite.artifacts = packagedArtifacts();
    scratchRoot = mkdtempSync(join(tmpdir(), scratchPrefix));
    suite.r2 = await startLoopbackR2(scratchRoot);
  });

  afterEach(async () => {
    suite.r2.corruptSeatd = false;
    while (sandboxes.length > 0) await sandboxes.pop()!.cleanup();
  });

  afterAll(() => {
    suite.r2?.stop();
    if (scratchRoot) rmSync(scratchRoot, { recursive: true, force: true });
  });

  return suite;
}
