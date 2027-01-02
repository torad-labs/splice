// The machine the door-sessions checks start `claude` on: this one, whose `claude` is on its own door. Every call boots
// its own. The second machine, whose `claude` was on the door a box shared, went with share mode.

import { slottedHead } from "../../desktop/lib/desktop.ts";
import { Splice, freePort } from "../../server/lib/harness.ts";
import { Upstream } from "../../server/lib/upstream.ts";
import type { Started } from "./launch.ts";

export class Machines {
  /** The sessions a check started, stopped before their machines. */
  readonly started: Started[] = [];
  private readonly astra = new Upstream("astra", "astra-large").start();
  private here: Splice | undefined;

  static async boot(): Promise<Machines> {
    const m = new Machines();
    try {
      // no head is `claude`, so `claude` is on the door
      m.here = await Splice.boot(
        slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: m.astra.url, big: "astra-large", small: "astra-small" }),
      );
    } catch (e) {
      await m.dispose();
      throw e;
    }
    return m;
  }

  /** This machine. */
  get s(): Splice {
    return this.here!;
  }

  async dispose(): Promise<void> {
    await Promise.all(this.started.map((x) => x.stop()));
    await this.here?.dispose();
    this.astra.stop();
  }
}
