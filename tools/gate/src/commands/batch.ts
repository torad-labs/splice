// `gate batch` — tests every pull request that is ready to land together, once, and lands them when that passes. Each of them
// passed alone; on Dec 29, 2026 two that did turned main red together.
//
// When a batch fails, the pull requests before the first one that breaks it land, that one gets a failed `batch` check and a
// comment naming the pull request it clashes with, and the ones after it go into the next batch. The search runs beside the
// next batch. Nothing is kept on this machine: stop it at any point and run it again, and it goes on from what GitHub shows.
import { closeTrial, comment, isMerged, link, look, type Member, mainFailures, mainSha, openTrial, refuse, type Trial, verdictOf, wasTold } from "../batch/github.ts";
import { errorMessage } from "../lib/handled-error.ts";

export const usage = "batch --land-with <script> [--watch] [--only N,N] [--no-land]   test the ready pull requests together, then land them";

/** How many parts of a failed batch are tested at once. Three find the culprit among 4 in one round and among 16 in two. */
const PARTS_AT_ONCE = 3;

interface Options {
  /** Merges one pull request: called with its number and its tested commit, as the campaign's merge.sh is. */
  readonly landWith: string;
  readonly watch: boolean;
  readonly only?: ReadonlySet<number>;
  readonly land: boolean;
  readonly wait: () => Promise<void>;
}

function parse(argv: readonly string[]): Options | undefined {
  let landWith: string | undefined, only: Set<number> | undefined, seconds = 60, watch = false, land = true;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--watch") watch = true;
    else if (argv[i] === "--no-land") land = false;
    else if (argv[i] === "--land-with") landWith = argv[++i];
    else if (argv[i] === "--only") only = new Set((argv[++i] ?? "").split(",").map(Number));
    else if (argv[i] === "--poll-seconds") seconds = Number(argv[++i]);
    else return undefined;
  }
  return landWith === undefined ? undefined : { landWith, watch, land, wait: () => Bun.sleep(seconds * 1000), ...(only && { only }) };
}

const names = (members: readonly Member[]): string => members.map((member) => `#${member.number}`).join(", ");

/** Merges [members] in order; one that cannot be merged is named and the rest go on. */
async function land(members: readonly Member[], options: Options): Promise<void> {
  if (!options.land) return console.log(`${names(members)} would land now (--no-land).`);
  for (const member of members) {
    if (await isMerged(member)) continue;
    await Bun.spawn([options.landWith, String(member.number), member.sha], { stdout: "inherit", stderr: "inherit" }).exited;
  }
}

/** The smallest count above [passes] for which [test] fails, given that [fails] does. [passed] hears each larger count that passed. */
async function firstFailing(passes: number, fails: number, test: (count: number) => Promise<boolean>, passed: (count: number) => Promise<void>): Promise<number> {
  let low = passes, high = fails;
  while (high - low > 1) {
    const parts = Math.min(PARTS_AT_ONCE, high - low - 1);
    const counts = Array.from({ length: parts }, (_, i) => low + Math.round(((i + 1) * (high - low)) / (parts + 1)));
    const results = await Promise.all(counts.map(test));
    const failed = results.indexOf(false);
    const before = failed === -1 ? counts.at(-1)! : counts[failed - 1];
    if (failed !== -1) high = counts[failed]!;
    if (before !== undefined) {
      low = before;
      await passed(low);
    }
  }
  return high;
}

/** Finds the pull request that breaks [batch], lands the ones before it and tells it what it clashes with. */
async function split(batch: Trial, jobs: readonly string[], options: Options): Promise<void> {
  const { base, members } = batch;
  const passes = async (part: readonly Member[]): Promise<boolean> => {
    const trial = await openTrial(base, part, batch);
    if (trial === undefined) return false;
    const { kind } = await verdictOf(trial, options.wait);
    await closeTrial(trial);
    return kind === "passed";
  };
  const place = await firstFailing(0, members.length, (count) => passes(members.slice(0, count)), (count) => land(members.slice(0, count), options));
  const culprit = members[place - 1]!, before = members.slice(0, place - 1);
  await refuse(culprit, batch, "Fails together with other pull requests; finding which");
  console.log(`#${culprit.number} breaks the batch (${jobs.join(", ")}). Finding what it clashes with.`);
  const partner = await firstFailing(-1, before.length, (count) => passes([...before.slice(0, count), culprit]), async () => {});
  const other = partner === 0 ? "main" : `#${before[partner - 1]!.number}`;
  const told = `Clashes with ${other}. Bring main in, fix it and push.`;
  console.log(`#${culprit.number} clashes with ${other}.`);
  if (await wasTold(culprit, told)) return;
  await comment(culprit, `This passes alone and fails together with ${other}${partner === 0 ? " as it is now" : ""}: ${jobs.join(", ")} ([the batch](${link(batch)})). ` +
    `It was left out. Merge main into this branch${partner === 0 ? "" : ` once ${other} has landed`}, fix it and push: the new commit joins the next batch by itself.`);
  await refuse(culprit, batch, told);
}

export async function batch(argv: readonly string[]): Promise<number> {
  const options = parse(argv);
  if (options === undefined) {
    console.error(`usage: bun tools/gate ${usage}`);
    return 2;
  }
  /** The batches this process is working on, by pull request number, and the searches beside them. */
  const active = new Map<number, Trial>();
  const searches = new Set<Promise<void>>();
  let redMain: string | undefined, stopped = false;

  const settle = async (trial: Trial): Promise<void> => {
    const verdict = await verdictOf(trial, options.wait);
    if (verdict.kind === "passed") {
      console.log(`${names(trial.members)} passed together: ${link(trial)}`);
      await land(trial.members, options);
    } else if (verdict.kind === "failed") {
      const red = await mainFailures();
      if (verdict.jobs.every((job) => red.includes(job))) {
        redMain = await mainSha();
        console.log(`main itself is red (${red.join(", ")}). Merge its fix alone with ${options.landWith}; the next batch starts when main changes.`);
      } else {
        const search = split(trial, verdict.jobs, options).then(() => closeTrial(trial))
          .catch((error) => {
            stopped = true;
            console.error(`batch: the search in ${link(trial)} stopped; the next run goes on with it: ${errorMessage(error)}`);
          })
          .finally(() => { active.delete(trial.number); searches.delete(search); });
        searches.add(search);
        return;
      }
    }
    await closeTrial(trial);
    active.delete(trial.number);
  };

  const step = async (): Promise<boolean> => {
    const { ready, unfinished } = await look();
    let trial = unfinished.find(({ number }) => !active.has(number));
    if (trial === undefined) {
      const busy = new Set([...active.values()].flatMap(({ members }) => members.map(({ number }) => number)));
      const members = ready.filter(({ number }) => !busy.has(number) && (options.only?.has(number) ?? true));
      const main = await mainSha();
      if (members.length === 0 || main === redMain) return false;
      trial = await openTrial(main, members);
      if (trial === undefined) return false;
      console.log(`Testing ${names(trial.members)} together: ${link(trial)}`);
    }
    active.set(trial.number, trial);
    try {
      await settle(trial);
    } catch (error) {
      active.delete(trial.number);
      throw error;
    }
    return true;
  };

  if (!options.watch) {
    if (!(await step())) console.log("No pull request is ready to land.");
    await Promise.all(searches);
    return stopped ? 1 : 0;
  }
  for (;; await options.wait()) {
    try {
      await step();
    } catch (error) {
      console.error(`batch: GitHub did not answer, trying again: ${errorMessage(error)}`);
    }
  }
}
