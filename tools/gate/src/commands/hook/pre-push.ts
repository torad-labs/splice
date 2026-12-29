import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { type Layout } from "../../lib/repo.ts";
import { acquireRunSentinel, describeOpenRun } from "../../lib/sentinel.ts";
import { APP_CHECK, PACKAGED_TEST, packagedTestReason } from "../../lib/packaged-worker.ts";
import { readProfile } from "../../lib/prepush-timing.ts";
import { hasConsoleJvm } from "../../lib/console-assets.ts";
import { namesRunner } from "../../lib/elsewhere.ts";
import { isoSeconds } from "../../lib/slot.ts";
import { impactClause, impactLines, testArgs } from "../../lib/test-impact.ts";
import { narrowBunTest } from "../../lib/test-select.ts";
import { withBuildDeps } from "../../lib/project-deps.ts";
import { decisionLine, type Leg, legsWithoutInputs, prePushScope, publicationLegs, shadowJarDecision } from "../../lib/prepush-scope.ts";
import { type CatalogImpact, catalogImpactOf } from "../../lib/catalog-scope.ts";
import { catalogRule, repoScope } from "../../lib/scope.ts";
import { cancelledBySignal, RUN_ALREADY_OPEN_EXIT } from "../run.ts";
import { type PushedRef, explicitPush, movedRefs, pushedPaths, judgedBase } from "./refs.ts";
import {
  KOTLIN, type GradleModule, gradleModules, moduleOf, featurePush, testSelection, textBefore, buildTextsIn, multipleBases,
  readModuleGraph,
} from "./selection.ts";
import {
  type HookDeps, type Judged, judgedRun, redNote, failureLines, absentMachine, keptOffHere, slotRunner,
} from "./gradle.ts";
import { lintLeg } from "./lint-leg.ts";
import { seconds, readLadder, runDirectLegs, runLegsElsewhere, errorText } from "./legs.ts";

/** How often the branch is looked at while gradle runs: a push whose branch moved is refused at the end, so its run stops. */
const MOVED_POLL_MS = 20_000;
/** The ladder legs that read no code: the commit's title, its attribution trailers, the no-Python wall and the ast-grep walls. They
 *  run before gradle starts, and gradle starts only once they pass. They take 6 to 22 s. Started beside gradle, a red one
 *  stopped the run, and the stop also ended the warm pre-push daemon: four ended in one evening, three logging
 *  "cancel requested but timed out", and a cold daemon costs a guessed 50 to 150 CPU-seconds. */
const NO_CODE_LEGS: ReadonlySet<string> = new Set(["prTitle", "attribution", "noPython", "gateRules"]);
/** The legs that only read the commit: its title, trailers and text, the allowlist and the module law, and whether the
 *  hub's binaries are there. They run on any machine. Every other leg builds, tests, type-checks or audits, and on a
 *  machine whose runs go elsewhere it is not run (elsewhere.ts, keptOffThisMachine). */
const READS_THE_COMMIT: ReadonlySet<string> = new Set([...NO_CODE_LEGS, "secretScanAllowlist", "moduleLawRead", "mcpHubBinaries"]);
/** Of those, the legs that read what only this machine has, and so run here even where every other leg goes through the runner:
 *  the title and the attribution trailers are read from .git, which the tree a runner receives does not carry, and the hub's
 *  binaries are this machine's own build output. Each is a git read or a file test. */
const NEEDS_THIS_MACHINE: ReadonlySet<string> = new Set(["prTitle", "attribution", "mcpHubBinaries"]);

/** The ktlint tasks a module's `check` runs, by name. The plugin wires `check` to one task per source set and to the script task,
 *  never to the `ktlintCheck` aggregate (the dry run of the pre-push task list shows no aggregate in the graph), so excluding the
 *  aggregate alone excluded nothing. Gradle's `--exclude-task` also drops the tasks only an excluded one reaches
 *  (runKtlintCheckOver..., loadKtlintReporters) and keeps any another task needs. A source set missing from this list keeps its
 *  gradle lint, so the list can fall behind without losing coverage; it cannot lint less than it did. */
const KTLINT_TASKS = [
  "ktlintCheck",
  "ktlintMainSourceSetCheck",
  "ktlintTestSourceSetCheck",
  "ktlintTestFixturesSourceSetCheck",
  "ktlintLawFixturesSourceSetCheck",
  "ktlintKotlinScriptCheck",
];
/** The batched ktlint, as a failed leg is named in the verdict. */
const KTLINT_LEG: Leg = { task: "ktlint", command: ["ktlint"] };
/** The runner, as a failed leg is named in the verdict when it ended before the legs it took reported: they have no verdict. */
const RUNNER_LEG: Leg = { task: "runner", command: ["runner"] };

/** Why a push cannot take the batched ktlint, or undefined when it can. ktlint's verdict on a file is a function of the file's
 *  bytes, the rule file and ktlint's version, so a file the push did not change keeps the verdict it had when it last passed,
 *  unless one of those moved: any .editorconfig, a catalog entry every module's build reads (ktlint's own version is one: build-logic
 *  reads it), or build-logic, which configures the plugin. Then gradle lints every module in scope, as it always did. A catalog
 *  entry only module scripts read moves no verdict; a catalog changed and not read ([catalog] absent) may have. */
export function ktlintFullRunReason(changed: readonly string[], catalog?: CatalogImpact): string | undefined {
  if (changed.some((path) => path === ".editorconfig" || path.endsWith("/.editorconfig"))) return ".editorconfig changed";
  const versions = changed.find((path) => catalogRule(path) !== undefined);
  if (versions !== undefined) {
    if (catalog === undefined) return `${versions} changed, and what changed in it was not read`;
    if (catalog.kind === "full") return catalog.why;
  }
  if (changed.some((path) => path.startsWith("build-logic/"))) return "build-logic changed";
  return undefined;
}

export async function judgeIn(
  lay: Layout,
  root: string,
  head: string,
  refs: readonly PushedRef[],
  pushed: readonly PushedRef[],
  deps: HookDeps,
  started: number,
  remoteName: string,
): Promise<number> {
  const judgeLay: Layout = { repoRoot: root, buildRoot: root };
  let changed: string[];
  let legs: readonly Leg[];
  try {
    changed = pushedPaths(lay.repoRoot, refs);
    legs = deps.legs ?? readLadder(root);
  } catch (error) {
    console.error(`pre-push: ✗ cannot scope the push: ${errorText(error)}`);
    return 1;
  }
  const missing = legsWithoutInputs(legs);
  if (missing.length > 0) {
    console.error(`pre-push: ✗ ladder rows declare no inputs, so the push cannot be scoped: ${missing.join(", ")}`);
    return 1;
  }
  const open = (deps.openRun ?? acquireRunSentinel)(head, root);
  if (open !== null) {
    console.error(`pre-push: refusing — a verdict is already open over the pre-push build tree (${describeOpenRun(open)})`);
    return RUN_ALREADY_OPEN_EXIT;
  }

  // Publication needs the history and policy checks, not a local reconstruction of the CI build graph.
  if (featurePush(lay.repoRoot, refs[0])) {
    const checks = publicationLegs(legs, changed);
    // The commits of a machine that names a runner were not linted there (commitGate), so the push is. Any other push has gradle
    // lint every module in scope.
    const lint = namesRunner({ buildRoot: lay.repoRoot, env: Bun.env }) ? await lintLeg(root, changed) : undefined;
    const [failed, linted] = await Promise.all([runDirectLegs(root, checks), runLegsElsewhere(root, lint === undefined ? [] : [lint])]);
    const moved = movedRefs(lay.repoRoot, refs);
    const errors = [...failed, ...linted.failed].map(leg => leg.task);
    if (linted.broken !== undefined) errors.push(linted.broken);
    if (moved.length) errors.push("moved");
    const scope = `publication: prTitle${[...checks, ...(lint === undefined ? [] : [lint])].map(leg => ", " + leg.task).join("")}; validation: required PR CI`;
    deps.timings?.({
      at: isoSeconds(new Date()), sha: head, scope, gradleS: null, cancelled: null, configS: null, tasks: [],
      verdict: errors.length ? `fail:${errors.join(",")}` : "sent:pr-ci",
    });
    if (errors.length) {
      console.error(`PRE-PUSH: FAIL — ${head}: ${errors.join(", ")} ${moved.join("; ")}`);
      return 1;
    }
    console.log(`PRE-PUSH: SENT — ${head}; ${scope}. Open or update a PR before merging. — ${seconds(started)}`);
    return 0;
  }

  const modules = gradleModules(root);
  const graph = withBuildDeps(modules, readModuleGraph(root), (module) => {
    const script = join(root, module.dir, "build.gradle.kts");
    return existsSync(script) ? readFileSync(script, "utf8") : undefined;
  });
  // A changed version catalog, read entry by entry against the base: which modules' scripts read what changed (catalog-scope.ts).
  // A catalog the reading cannot place runs every module, and so does one this read fails on.
  let catalog: CatalogImpact | undefined;
  try {
    catalog = catalogImpactOf({
      changed,
      scope: repoScope(),
      read: (path) => (existsSync(join(root, path)) ? readFileSync(join(root, path), "utf8") : undefined),
      before: (path) => textBefore(lay.repoRoot, refs, path),
      texts: () => buildTextsIn(root, modules),
    });
  } catch (error) {
    catalog = { kind: "full", why: `the version catalog could not be read: ${errorText(error)}` };
  }
  const scope = prePushScope({
    legs,
    modules: modules.map((module) => module.path),
    moduleOf: (file) => moduleOf(modules, file),
    changed,
    graph,
    scope: repoScope(),
    ...(catalog === undefined ? {} : { catalog }),
  });
  // The packaged code-mode test reruns the worker's suites against the fat jar. A push that cannot change what the worker loads
  // from that jar skips it, and the verdict says so; one that can runs it, and the log names the path that decided.
  const packaged = scope.gradle.includes(APP_CHECK) ? packagedVerdict(lay.repoRoot, root, refs, modules, graph, changed) : undefined;
  const skipPackaged = packaged?.runs === false;
  // The unit suites the push runs: the classes the diff reaches in each module the scope checks, or the full suite when a
  // scope.json `full` path changed. A push that starts no gradle has no test run to narrow.
  const checkedModules = scope.gradle.flatMap((task) => (task.endsWith(":check") ? task.slice(0, -":check".length) : []));
  const impact = scope.gradle.length === 0 || hasConsoleJvm(scope.gradle) ? undefined : testSelection(root, lay.repoRoot, refs, modules, graph, changed, checkedModules);
  const tests = impact === undefined ? { tasks: [], options: [] } : testArgs(impact, checkedModules, modules.map((module) => module.path));
  const summary = `${scope.summary}${impact === undefined ? "" : `; ${impactClause(impact)}`}`;
  const scopeClause = `; scope: ${summary}${skipPackaged ? `; ${PACKAGED_TEST} skipped: ${PACKAGED_SKIPPED}` : ""}`;
  const packagedWhy = packaged?.runs === true ? packaged.why : undefined;
  console.error("── scope ──");
  for (const ref of refs) console.error(`  judged against ${judgedBase(lay.repoRoot, ref).why}`);
  for (const line of scope.decisions) console.error(decisionLine(line));
  console.error(decisionLine(shadowJarDecision(scope.legs, packaged?.runs === true, packagedWhy)));
  console.error(
    decisionLine({
      kind: "check",
      name: PACKAGED_TEST,
      selected: packaged?.runs === true,
      why:
        packaged === undefined
          ? ":app:check is not in this push, so the packaged test is not run"
          : packaged.runs
            ? packaged.why
            : PACKAGED_SKIPPED,
    }),
  );
  console.error(`── scope: ${scope.summary} ──`);
  if (impact !== undefined) {
    const [mode, ...detail] = impactLines(impact);
    console.error(`── ${mode} ──`);
    for (const line of detail) console.error(line);
  }
  if (packaged !== undefined) console.error(`── ${PACKAGED_TEST} ${packaged.runs ? `runs: ${packaged.why}` : `skipped: ${PACKAGED_SKIPPED}`} ──`);

  // ktlint is not run per module on every push (the plugin's lint step is never cached, so each of up to 31 modules in scope re-linted
  // every source it has, however little the push touched). It runs once over the Kotlin the push changes, in the modules gradle would
  // have linted, unless something that moves ktlint's verdict on an untouched file changed too.
  // Where this machine runs no builds, checks or tests, the lint is not run here either: gradle lints, on the machine that
  // takes the tier.
  const offHere = (deps.keptOff ?? (deps.gate === undefined ? keptOffHere : () => false))(root);
  const fullKtlint = deps.ktlint === undefined ? undefined : offHere ? "this machine runs no checks" : ktlintFullRunReason(changed, catalog);
  const batchKtlint = deps.ktlint !== undefined && fullKtlint === undefined;
  const ktlintFiles = batchKtlint ? changed.filter((path) => KOTLIN.test(path) && moduleOf(modules, path) !== undefined && existsSync(join(root, path))) : [];
  if (batchKtlint) console.error(`── ktlint: ${ktlintFiles.length} changed Kotlin file(s) in one run; gradle skips its per-module ktlintCheck ──`);
  else if (fullKtlint !== undefined) console.error(`── ktlint: gradle lints every module in scope (${fullKtlint}) ──`);

  const sha = head.slice(0, 7);
  const judgedWhat = `the pushed sha ${sha}, checked out clean in the pre-push build tree`;

  // A push that cannot pass never runs gradle to the end. A red direct leg fails the push whatever gradle says, and a branch that
  // moved fails it however gradle ends, so the run's remaining minutes would compute a verdict nobody reads. A gradle red is not
  // such a verdict: --continue lists every failure at once, so a red gradle runs to the end. Gradle first WAITS for the legs that
  // read no code (NO_CODE_LEGS), and a reason heard while it waits keeps it from starting at all: stopping a run that started also
  // ends the warm pre-push daemon.
  const stopper = new AbortController();
  let gradlePhase: "waiting" | "running" | "done" = scope.gradle.length > 0 ? "waiting" : "done";
  let stoppedFor: string | undefined;
  const stopGradle = (reason: string): void => {
    if (stoppedFor !== undefined || gradlePhase === "done") return;
    stoppedFor = reason;
    if (gradlePhase === "waiting") {
      console.error(`  ! ${reason}: gradle will not start, because this push cannot pass`);
      return;
    }
    console.error(`  ! ${reason}: stopping gradle, because this push cannot pass`);
    stopper.abort();
  };

  // A test leg that is one `bun test <dir>` run keeps only the test files the diff can affect.
  const selectedLegs = scope.direct.flatMap((leg) => narrowBunTest(root, leg, changed) ?? []);
  // On a machine whose runs go elsewhere, only the legs that read the commit run here. The rest are named and left to the
  // pull request's checks, which run them on GitHub.
  const unrunLegs = offHere ? selectedLegs.filter((leg) => !READS_THE_COMMIT.has(leg.task)) : [];
  const directLegs = selectedLegs.filter((leg) => !unrunLegs.includes(leg));
  if (unrunLegs.length > 0) {
    const names = unrunLegs.map((leg) => leg.task).join(", ");
    console.error(`── not run on this machine, which runs no builds, checks or tests: ${names}. The pull request's checks run them ──`);
  }
  // There, the legs that read the commit and need nothing of this machine go through its runner too, in one job before
  // gradle starts: the walls and the no-Python scan are ast-grep over the whole tree, and a few pushes at once took every core here.
  const sentLegs = offHere ? directLegs.filter((leg) => !NEEDS_THIS_MACHINE.has(leg.task)) : [];
  const noCodeLegs = directLegs.filter((leg) => NO_CODE_LEGS.has(leg.task) && !sentLegs.includes(leg));
  const codeLegs = directLegs.filter((leg) => !NO_CODE_LEGS.has(leg.task) && !sentLegs.includes(leg));
  // Every other direct leg runs alongside gradle, so a leg never waits for the slot. The verdict reads both.
  if (codeLegs.length > 0) console.error("── direct legs (no gradle) ──");
  const direct = runDirectLegs(root, codeLegs, (leg) => stopGradle(`${leg.task} failed`));
  const linted =
    deps.ktlint === undefined || ktlintFiles.length === 0 ? Promise.resolve(false) : ktlintLeg(deps.ktlint, root, ktlintFiles, () => stopGradle("ktlint failed"));
  let failedNoCode: Leg[] = [];
  if (noCodeLegs.length > 0 || sentLegs.length > 0) {
    if (noCodeLegs.length > 0) console.error(`── ${noCodeLegs.map((leg) => leg.task).join(", ")}: they read no code, so they pass before gradle starts ──`);
    if (sentLegs.length > 0) console.error(`── ${sentLegs.map((leg) => leg.task).join(", ")}: sent off this machine, and they pass before gradle starts ──`);
    const [here, sent] = await Promise.all([runDirectLegs(root, noCodeLegs), runLegsElsewhere(root, sentLegs)]);
    failedNoCode = [...here, ...sent.failed, ...(sent.broken === undefined ? [] : [RUNNER_LEG])];
    if (sent.broken !== undefined) stopGradle(sent.broken);
    else if (failedNoCode.length > 0) stopGradle(`${failedNoCode.map((leg) => leg.task).join(", ")} failed`);
  }
  const judgedLegs = directLegs.length;
  let judged: Judged | undefined;
  let movedWhile: string[] = [];
  let gradleSeconds: number | null = null;
  // Check for a runner before the last branch look, so a stop or moved ref cannot start a tier after that look.
  const askMachine = deps.noMachine ?? (deps.gate === undefined ? absentMachine : undefined);
  const unrun = gradlePhase === "waiting" && stoppedFor === undefined && askMachine !== undefined ? await askMachine(root, [...scope.gradle, ...tests.tasks]) : undefined;
  // The branch is looked at once more before gradle starts: one that moved while the legs ran fails the push however gradle ends.
  if (gradlePhase === "waiting" && stoppedFor === undefined) {
    const movedBefore = movedRefs(lay.repoRoot, pushed);
    if (movedBefore.length > 0) {
      movedWhile = movedBefore;
      stopGradle("the branch moved");
    }
  }
  const notStarted = gradlePhase === "waiting" ? stoppedFor : undefined;
  const gradleStartedAt = Date.now();
  if (unrun !== undefined) {
    console.error(`── gate tier (gradle): not started. ${unrun}: no machine is there to take it, and it never runs on this one ──`);
  }
  if (gradlePhase === "waiting" && notStarted === undefined && unrun === undefined) {
    gradlePhase = "running";
    console.error("── gate tier (gradle, scoped to the push) ──");
    const gradleStarted = performance.now();
    const watch = setInterval(() => {
      const moved = movedRefs(lay.repoRoot, pushed);
      if (moved.length === 0) return;
      movedWhile = moved;
      stopGradle("the branch moved");
    }, deps.movedPollMs ?? MOVED_POLL_MS);
    try {
      const runner = deps.gate ?? slotRunner(judgeLay, "pre-push", true, batchKtlint ? KTLINT_TASKS.map((task) => `--exclude-task=${task}`) : []);
      const options = [...(skipPackaged ? [`--exclude-task=${PACKAGED_TEST}`] : []), ...tests.options];
      judged = await judgedRun(runner, root, modules, [...scope.gradle, ...tests.tasks], deps.rivalLive, stopper.signal, options);
    } finally {
      clearInterval(watch);
    }
    gradleSeconds = (performance.now() - gradleStarted) / 1000;
    const waited = /admitted after (\d+)s/.exec(judged.output)?.[1];
    console.error(`pre-push timing: gradle ${seconds(gradleStarted)}${waited === undefined ? "" : `, of which ${waited} s waiting for the build lock`}`);
  }
  gradlePhase = "done";
  const failedLegs = [...failedNoCode, ...(await direct), ...((await linted) ? [KTLINT_LEG] : [])];
  const elapsed = seconds(started);
  // Gradle ended by OUR stop is cancelled, not red: only a run that ended by itself, or by a signal that is not ours, is judged.
  const gradleCancelled = stoppedFor !== undefined && judged !== undefined && cancelledBySignal(judged.status);
  // No machine was there to take the tier, and it never runs on this one: not a red, and not a pass of Gradle either.
  const gradleUnrun = unrun !== undefined;
  const gradleRed = judged !== undefined && judged.status !== 0 && !gradleCancelled;
  const red = [...failedLegs.map((leg) => leg.task), ...(gradleRed ? ["gradle"] : [])];
  const moved = movedWhile.length > 0 ? movedWhile : red.length > 0 ? [] : movedRefs(lay.repoRoot, pushed);
  const stoppedNote = gradleCancelled
    ? ` (gradle stopped after ${(gradleSeconds ?? 0).toFixed(1)} s: ${stoppedFor})`
    : notStarted !== undefined
      ? ` (gradle not started: ${notStarted})`
      : "";
  const record = (verdict: string): void => {
    if (deps.timings === undefined) return;
    const profile = judged === undefined ? { configS: null, tasks: [] } : readProfile(root, gradleStartedAt);
    deps.timings({
      at: isoSeconds(new Date()),
      sha: head,
      scope: summary,
      gradleS: gradleSeconds === null ? null : Math.round(gradleSeconds * 10) / 10,
      ...profile,
      cancelled: gradleCancelled ? (stoppedFor ?? null) : null,
      verdict,
    });
  };
  if (red.length === 0 && moved.length > 0) {
    record("fail:moved");
    console.log(`PRE-PUSH: FAIL — judged ${judgedWhat}${scopeClause}`);
    console.error(`pre-push: ✗ the branch moved while the gate judged: ${moved.join("; ")}${stoppedNote}`);
    console.error(`pre-push: name the sha and git sends exactly what the gate judged: ${explicitPush(remoteName, pushed)}`);
    return 1;
  }
  const legsLeft =
    unrunLegs.length === 0 ? "" : ` ${unrunLegs.length} check(s) were not run on this machine, which runs none: ${unrunLegs.map((leg) => leg.task).join(", ")}.`;
  if (red.length === 0 && gradleUnrun) {
    record(unrunLegs.length === 0 ? "sent:gradle-unrun" : "sent:gradle-legs-unrun");
    console.log(`PRE-PUSH: SENT, GRADLE NOT RUN — judged ${judgedWhat} by its direct legs alone${scopeClause}`);
    console.error(
      `pre-push: ✓ ${judgedLegs} direct leg(s). Gradle did not run: no machine was there to take it, and it never runs on this one.${legsLeft} ` +
        `The pull request's checks run the same suites on GitHub, and main takes nothing they have not passed — ${elapsed}`,
    );
    return 0;
  }
  if (red.length === 0 && unrunLegs.length > 0) {
    record("sent:legs-unrun");
    console.log(`PRE-PUSH: SENT, ${unrunLegs.length} CHECK(S) NOT RUN — judged ${judgedWhat} by ${judgedLegs} direct leg(s)${judged ? " and gradle" : ""}${scopeClause}`);
    console.error(
      `pre-push: ✓ ${judgedLegs} direct leg(s)${judged ? " and gradle" : ", no gradle"}.${legsLeft} ` +
        `The pull request's checks run them on GitHub, and main takes nothing they have not passed — ${elapsed}`,
    );
    return 0;
  }
  if (red.length === 0) {
    record("pass");
    const rerun = judged?.reran ? "; passed on the rerun after a collision" : "";
    console.log(`PRE-PUSH: PASS — judged ${judgedWhat}${rerun}${scopeClause}`);
    console.error(`pre-push: ✓ ${judgedLegs} direct leg(s)${judged ? " and gradle" : ", no gradle"} — ${elapsed}`);
    return 0;
  }
  record(`fail:${[...red, ...(moved.length > 0 ? ["moved"] : [])].join(",")}`);
  console.log(`PRE-PUSH: FAIL — judged ${judgedWhat}${scopeClause}`);
  if (judged !== undefined && gradleRed) for (const line of failureLines(root, judged.output)) console.error(line);
  console.error(`pre-push: ✗ ${red.join(", ")}${judged && gradleRed ? redNote(judged) : ""}${stoppedNote} — ${elapsed}`);
  if (moved.length > 0) {
    console.error(`pre-push: the branch also moved while the gate judged: ${moved.join("; ")}`);
    console.error(`pre-push: name the sha and git sends exactly what the gate judged: ${explicitPush(remoteName, pushed)}`);
  }
  return 1;
}

const PACKAGED_SKIPPED = "nothing the push changes can change what the code-mode worker loads";

/** Whether the push runs the packaged code-mode test, and why it does. What the judgement cannot read keeps the test, a
 *  judgement that throws included: the push runs one more task rather than fail on a question of load. */
function packagedVerdict(
  repoRoot: string,
  root: string,
  refs: readonly PushedRef[],
  modules: readonly GradleModule[],
  graph: ReturnType<typeof readModuleGraph>,
  changed: readonly string[],
): { readonly runs: true; readonly why: string } | { readonly runs: false } {
  try {
    if (multipleBases(repoRoot, refs)) return { runs: true, why: "the same tip is being pushed against different bases" };
    const why = packagedTestReason({ root, modules, graph, changed, before: (path) => textBefore(repoRoot, refs, path) });
    return why === undefined ? { runs: false } : { runs: true, why };
  } catch (error) {
    return { runs: true, why: `what the worker loads cannot be read: ${errorText(error)}` };
  }
}

/** The batched ktlint over [files], printed like a direct leg. True when it found something or could not judge; [onRed] hears that
 *  at once, while gradle still runs. */
async function ktlintLeg(lint: NonNullable<HookDeps["ktlint"]>, root: string, files: readonly string[], onRed: () => void): Promise<boolean> {
  const started = performance.now();
  const verdict = await lint(root, files);
  if ("error" in verdict) {
    onRed();
    console.error(`  ✗ ktlint could not judge: ${verdict.error}`);
    return true;
  }
  if (verdict.findings.length > 0) {
    onRed();
    console.error(`  ✗ ktlint (${verdict.findings.length} finding(s) in the ${files.length} changed Kotlin file(s))`);
    for (const finding of verdict.findings) console.error(`    ${finding.line}`);
    return true;
  }
  console.error(`  ✓ ktlint (${files.length} changed Kotlin file(s)) — ${seconds(started)}`);
  return false;
}
