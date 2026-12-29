// What a reply-stream check runs on: a Splice of its own with two heads, one on an OpenAI-compatible upstream and one
// on Anthropic's Messages API, the door turned on, and every follower it opens closed at the end.

import { type Door, slottedHead, turnOn } from "../../desktop/lib/desktop.ts";
import { Splice, freePort } from "../../server/lib/harness.ts";
import { type Behaviour, Upstream } from "../../server/lib/upstream.ts";
import { Follower, SlowAnthropic, anthropicKeyHead } from "./live.ts";

export const ASTRA = "claude-astra--astra-large";
export const ANT = "claude-ant--claude-opus-5-5";

export class TwoHeads {
  readonly astra: Upstream;
  readonly ant: SlowAnthropic;
  s!: Splice;
  d!: Door;
  private readonly followers: Follower[] = [];

  /** [ant] and [astra] say how each model server writes its replies. */
  constructor(ant: { gapMs?: number; thoughts?: number; words?: number }, astra: Partial<Behaviour> = {}) {
    this.astra = new Upstream("astra", "astra-large", astra);
    this.ant = new SlowAnthropic("ant", ant);
  }

  async boot(): Promise<void> {
    this.astra.start();
    this.ant.start();
    this.s = await Splice.boot(
      slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: this.astra.url, big: "astra-large", small: "astra-small" }) +
        anthropicKeyHead({ key: "ant", command: "claude-ant", port: await freePort(), url: this.ant.url, model: "claude-opus-5-5" }),
    );
    this.d = turnOn(this.s, "--model", ASTRA);
  }

  /** A follower of [session], with [key] as Follower.open takes it. */
  async follow(session: string, key?: string | null): Promise<Follower> {
    const f = await Follower.open(this.s, session, key);
    this.followers.push(f);
    return f;
  }

  async dispose(): Promise<void> {
    for (const f of this.followers) f.close();
    await this.s?.dispose();
    this.astra.stop();
    this.ant.stop();
  }
}
