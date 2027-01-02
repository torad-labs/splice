// What a row does is written as a person would do it: they run a command and see what it prints. A scene keeps
// both, so the receipt can show everything the person was shown, and it keeps the row's assertions.
import { CA_PATH } from "./claude.ts";
import type { Machine } from "./machine.ts";
import type { Providers } from "./providers.ts";
import { type Assertion, plain, type Shown } from "./receipt.ts";
import type { Ran } from "./ssh.ts";

/** Claude Code started by a row talks to Splice and to nobody else. */
const QUIET = "DISABLE_AUTOUPDATER=1 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1";
/** The last words of every answer the chat stand-in gives. */
export const ANSWERED = "END";

export interface Turn {
  /** The model the person names. A head command has its own and is given none. */
  readonly model?: string;
  /** The command the person runs, when it is a head's own and not `claude-splice`. */
  readonly command?: string;
  /** Start a session under this id, or continue the one that has it. */
  readonly session: string;
  readonly resume?: boolean;
  /** Plain `claude`, outside Splice, on Claude Code's own login. */
  readonly own?: boolean;
}

export class Scene {
  readonly shown: Shown[] = [];
  readonly assertions: Assertion[] = [];
  readonly providerTurns: { at: string; provider: string; model?: string; during: string }[] = [];
  private step = "start";
  private counted = 0;

  /**
   * `claims` is everything the row must show, by the id its verdict is kept under. Nothing else is recorded, and
   * whatever of it nothing checked is a failure once the row is settled.
   */
  constructor(
    private readonly providers: Providers,
    readonly say: (line: string) => void,
    private readonly claims: ReadonlyMap<string, Pick<Assertion, "about" | "claim">>,
  ) {}

  /** Name what the row is doing now. Turns a provider answers from here on are recorded as answered during it. */
  during(step: string): void {
    this.collect();
    this.step = step;
    this.say(step);
  }

  private collect(): void {
    for (const turn of this.providers.turns(this.counted)) {
      this.providerTurns.push({ at: turn.at, provider: turn.provider, ...(turn.model ? { model: turn.model } : {}), during: this.step });
    }
    this.counted = this.providers.seen.length;
  }

  /** The turns providers answered while the row was in `step`. */
  turnsDuring(step: string): number {
    this.collect();
    return this.providerTurns.filter((turn) => turn.during === step).length;
  }

  /** The person runs `command` in a login shell with no terminal input, and the receipt keeps what they saw. */
  async person(machine: Machine, command: string, options: { timeoutS?: number; env?: string } = {}): Promise<Ran> {
    // Grouped, so that nothing to type and one stream apply to the whole line and not to the last command of a pipe;
    // and a download that fails is the line failing, not an empty script that ran.
    const line = `${options.env ? `export ${options.env}; ` : ""}set -o pipefail; { ${command}\n} </dev/null 2>&1`;
    const ran = await machine.run("person", line, { timeoutS: options.timeoutS ?? 300 });
    this.shown.push({
      step: this.step, machine: machine.name, command, exit: ran.code,
      seconds: Math.round(ran.seconds * 10) / 10, output: plain(ran.out + ran.err),
    });
    return ran;
  }

  /**
   * One turn from real Claude Code in the person's work folder: through `claude-splice`, or with plain `claude`
   * when the turn is Claude Code's own. True when it was answered.
   */
  async turn(machine: Machine, turn: Turn): Promise<boolean> {
    const session = turn.resume ? `--resume ${turn.session}` : `--session-id ${turn.session}`;
    // Plain Claude Code keeps its own list of authorities; the row's is named to it as a company's would be.
    const command = turn.own ? `NODE_EXTRA_CA_CERTS=${CA_PATH} timeout 170 claude` : `timeout 170 ${turn.command ?? "claude-splice"}`;
    const model = turn.model === undefined ? "" : ` --model ${turn.model}`;
    const ran = await this.person(
      machine,
      `cd ~/work && ${command}${model} ${session} -p "Count from 1 to 3 then say ${ANSWERED}." --output-format text`,
      { timeoutS: 180, env: QUIET },
    );
    return ran.code === 0 && ran.out.includes(ANSWERED);
  }

  /** Record the verdict on one of the row's claims: it holds when `problems` is empty. */
  check(id: string, problems: readonly string[]): void {
    const claim = this.claims.get(id);
    // Not every row claims everything a scenario can look at; a verdict nobody asked for is not kept.
    if (!claim || this.assertions.some((assertion) => assertion.id === id)) return;
    const verdict = problems.length === 0 ? "pass" : "fail";
    this.assertions.push({ id, ...claim, verdict, detail: problems.join("; ") });
    this.say(`  ${verdict === "pass" ? "pass" : "FAIL"}  ${id}${problems.length ? `: ${problems.join("; ")}` : ""}`);
  }

  /** Every claim that has no verdict yet fails, for `why`: a claim nothing looked at is not a claim that holds. */
  settle(why: string): void {
    for (const id of this.claims.keys()) this.check(id, [why]);
  }

  finish(): void {
    this.collect();
  }
}
