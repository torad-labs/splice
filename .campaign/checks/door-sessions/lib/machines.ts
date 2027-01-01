// The machines the door-sessions checks start `claude` on: this one, whose `claude` is on its own door, and another
// whose `claude` is on the door a box shares. Every call boots its own.

import { slottedHead } from "../../desktop/lib/desktop.ts";
import { type Box, box, doorOpen, node } from "../../door/lib/share.ts";
import { Splice, freePort } from "../../server/lib/harness.ts";
import { Upstream } from "../../server/lib/upstream.ts";
import type { Started } from "./launch.ts";

export class Machines {
  /** The sessions a check started, stopped before their machines. */
  readonly started: Started[] = [];
  private readonly astra = new Upstream("astra", "astra-large").start();
  private here: Splice | undefined;
  private shared: Box | undefined;
  private there: Splice | undefined;

  static async boot(): Promise<Machines> {
    const m = new Machines();
    try {
      // no head is `claude`, so `claude` is on the door
      m.here = await Splice.boot(
        slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: m.astra.url, big: "astra-large", small: "astra-small" }),
      );
      m.shared = await box();
      await doorOpen(m.shared);
      m.there = await node(m.shared, `\n[remote.claude]\nurl = "${m.shared.base}/door"\n`);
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

  /** The box that shares its door. */
  get b(): Box {
    return this.shared!;
  }

  /** The machine whose `claude` is on the box's door. */
  get n(): Splice {
    return this.there!;
  }

  async dispose(): Promise<void> {
    await Promise.all(this.started.map((x) => x.stop()));
    await this.here?.dispose();
    await this.there?.dispose();
    await this.shared?.s.dispose();
    this.shared?.astra.stop();
    this.astra.stop();
  }
}
