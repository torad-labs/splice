// The two commands the restart checks tell apart.

import { freePort, mockHead } from "./harness.ts";
import { Upstream } from "./upstream.ts";

export interface RestartPair {
  open: Upstream;
  pinned: Upstream;
  /** Each head's port, by its key. */
  ports: { open: number; pinned: number };
  toml: string;
}

/** `claude-open`, whose turns a restart hands over, and `claude-pinned`, on a runtime that pins conversations to slots,
 *  which stops whole. Each has a started upstream of its own. */
export async function restartPair(): Promise<RestartPair> {
  const open = new Upstream("open", "open-model").start();
  const pinned = new Upstream("pinned", "pinned-model").start();
  const ports = { open: await freePort(), pinned: await freePort() };
  const toml =
    mockHead({ key: "open", command: "claude-open", port: ports.open, url: open.url, model: "open-model" }) +
    mockHead({
      key: "pinned",
      command: "claude-pinned",
      port: ports.pinned,
      url: pinned.url,
      model: "pinned-model",
      provider: "quirks = { slot_affinity = true }",
    });
  return { open, pinned, ports, toml };
}
