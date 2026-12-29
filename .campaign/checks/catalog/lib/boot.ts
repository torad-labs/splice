// The splice most head-catalog checks boot: the `claude` head on the person's own Claude login, `astra` on a ChatGPT
// login and `borealis` on an API key, each on a stand-in provider. Every call is a home, ports and logins of its own.

import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Provider } from "../../harness/lib/capability.ts";
import { Splice, freePort, mockHead } from "../../server/lib/harness.ts";
import { Upstream } from "../../server/lib/upstream.ts";
import { CodexBackend, gptEnv, gptHead } from "../../speed/lib/codex.ts";
import { claudeHeadToml } from "./heads.ts";

export interface Catalog {
  s: Splice;
  backend: CodexBackend;
  borealis: Upstream;
  dispose(): Promise<void>;
}

export async function bootCatalog(): Promise<Catalog> {
  const logins = mkdtempSync(join(tmpdir(), "catalog-logins-"));
  const backend = CodexBackend.start([{ slug: "gpt-6-astra", tiers: [] }]);
  const borealis = new Upstream("borealis", "borealis-large").start();
  const anthropic = new Provider("anthropic").start();
  const stop = () => {
    backend.stop();
    borealis.stop();
    anthropic.stop();
    rmSync(logins, { recursive: true, force: true });
  };
  try {
    const s = await Splice.boot(
      claudeHeadToml({ port: await freePort(), url: anthropic.url }) +
        gptHead({ key: "astra", command: "claude-astra", port: await freePort(), backend: backend.url, model: "gpt-6-astra", dir: logins }) +
        mockHead({ key: "borealis", command: "claude-borealis", port: await freePort(), url: borealis.url, model: "borealis-large" }),
      gptEnv(backend.url),
    );
    return {
      s,
      backend,
      borealis,
      dispose: async () => {
        await s.dispose();
        stop();
      },
    };
  } catch (e) {
    stop();
    throw e;
  }
}
