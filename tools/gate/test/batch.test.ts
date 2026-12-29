// `gate batch` against a GitHub that remembers: a stand-in `gh` keeps the branches, pull requests and checks in one file, and
// a trial fails exactly when it holds two pull requests that clash. What lands, and what a person is told, is what counts.
import { expect, test } from "bun:test";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";

interface State {
  main: string;
  /** Pull requests that fail when they are together, or with main for 0. */
  clash: number[][];
  flaky: boolean;
  redMain: boolean;
  dieAfterLanding?: number;
  pulls: { number: number; ref: string; sha: string; state: string; body: string; base: string; merged: boolean; draft: boolean; red: boolean; named: boolean; gate: boolean }[];
  branches: Record<string, { sha: string; holds: number[] }>;
  attempts: Record<string, number>;
  comments: { number: number; body: string }[];
  landed: number[];
}

// The parts of a batch are tested side by side, so the stand-ins take turns with the file.
const TURN = String.raw`#!/usr/bin/env bun
import { mkdirSync, readFileSync, rmdirSync, writeFileSync } from "node:fs";
const file = process.env.FAKE_GITHUB, input = process.argv.includes("--input") ? await Bun.stdin.text() : "{}";
for (;;) try { mkdirSync(file + ".turn"); break; } catch { await Bun.sleep(1); }
process.on("exit", () => rmdirSync(file + ".turn"));
const s = JSON.parse(readFileSync(file, "utf8"));
`;

const GH = TURN + String.raw`const argv = process.argv.slice(3);
const done = (value) => { writeFileSync(file, JSON.stringify(s)); if (value !== undefined) console.log(JSON.stringify(value)); process.exit(0); };
const refuse = (status) => { console.error("gh: refused (HTTP " + status + ")"); process.exit(1); };
if (argv[0] === "graphql") done([{ data: { viewer: { login: "me" }, repository: { pullRequests: { nodes: s.pulls.filter((p) => p.state === "open" && p.base === "main").map((p) => ({
  number: p.number, body: p.body, isDraft: p.draft, isCrossRepository: false, mergeStateStatus: "CLEAN", headRefName: p.ref, headRefOid: p.sha, author: { login: "me" },
  commits: { nodes: [{ commit: { statusCheckRollup: { state: p.red ? "FAILURE" : "SUCCESS" }, status: { context: p.named ? { state: p.red ? "FAILURE" : "SUCCESS" } : null } } }] } })) } } } }]);
const method = argv[1], path = argv[2].replace("repos/torad-labs/splice/", ""), body = JSON.parse(input);
const has = (sha) => Object.values(s.branches).find((b) => b.sha === sha)?.holds ?? s.pulls.find((p) => p.sha === sha).holds;
const red = (holds) => s.clash.some((c) => c.every((n) => n === 0 || holds.includes(n)));
let m;
if (path === "git/ref/heads/main") done({ object: { sha: s.main } });
if (path === "git/refs") { const ref = body.ref.slice(11); if (s.branches[ref]) refuse(422); s.branches[ref] = { sha: body.sha, holds: [] }; done({}); }
if (method === "PATCH" && path.startsWith("git/refs/heads/")) { s.branches[path.slice(15)] = { sha: body.sha, holds: [] }; done({}); }
if (method === "DELETE") { delete s.branches[path.slice(15)]; done(); }
if (path === "merges") { const b = s.branches[body.base]; b.holds.push(s.pulls.find((p) => p.sha === body.head).number); b.sha = "t" + body.base.slice(-16) + b.holds.length; done({}); }
if ((m = /^pulls\?state=all&head=torad-labs:(.*)$/.exec(path))) done(s.pulls.filter((p) => p.ref === m[1]).map((p) => ({ number: p.number, body: p.body, head: { sha: p.sha } })));
if (path === "pulls") { const b = s.branches[body.head], number = 900 + s.pulls.length; s.pulls.push({ number, ref: body.head, sha: b.sha, holds: b.holds, state: "open", body: body.body, base: body.base, merged: false, draft: true, red: false }); done({ number, body: body.body, head: { sha: b.sha } }); }
if ((m = /^pulls\/(\d+)$/.exec(path))) { const p = s.pulls.find((q) => q.number === Number(m[1])); if (method === "PATCH") p.state = body.state; done({ number: p.number, body: p.body, head: { sha: p.sha, ref: p.ref }, merged_at: p.merged ? "now" : null }); }
if ((m = /^actions\/runs\?head_sha=(\w+)/.exec(path))) { const attempt = s.attempts[m[1]] ?? 1; const bad = s.redMain || red(has(m[1])) || (s.flaky && attempt === 1);
  done({ workflow_runs: [{ id: m[1], name: "ci", status: "completed", conclusion: bad ? "failure" : "success", run_attempt: attempt }] }); }
if ((m = /^actions\/runs\/(\w+)\/rerun-failed-jobs$/.exec(path))) { s.attempts[m[1]] = 2; done(); }
if (/^actions\/runs\/\w+\/jobs/.test(path)) done({ jobs: [{ name: "verify (gate-tests)", conclusion: "failure" }, { name: "lint", conclusion: "success" }] });
if (path.startsWith("actions/workflows/ci.yml/runs")) done({ workflow_runs: [{ id: "main", name: "ci", status: "completed", conclusion: "cancelled", run_attempt: 1 }, { id: "main", name: "ci", status: "completed", conclusion: s.redMain ? "failure" : "success", run_attempt: 1 }] });
if ((m = /^statuses\/(\w+)$/.exec(path))) { const p = s.pulls.find((q) => q.sha === m[1]); p.red = true; p.told = body.description; done({}); }
if ((m = /^commits\/(\w+)\/status$/.exec(path))) { const p = s.pulls.find((q) => q.sha === m[1]); done({ statuses: [{ context: "batch", description: p.told }] }); }
if ((m = /^issues\/(\d+)\/comments$/.exec(path))) { s.comments.push({ number: Number(m[1]), body: body.body }); done({}); }
if ((m = /^commits\/(\w+)\/check-runs\?check_name=gate$/.exec(path))) done({ check_runs: s.pulls.find((q) => q.sha === m[1]).gate ? [{ conclusion: "success" }] : [] });
refuse(404);
`;

const LAND = TURN + String.raw`const p = s.pulls.find((q) => q.number === Number(process.argv[3]));
if (process.argv[2] !== "--now" || p.sha !== process.argv[4]) { console.log("#" + p.number + " NOT MERGED: its head is " + p.sha); process.exit(1); }
p.merged = true; p.state = "closed"; s.landed.push(p.number); s.main = "main" + s.landed.length;
const die = s.dieAfterLanding === p.number; if (die) delete s.dieAfterLanding;
writeFileSync(file, JSON.stringify(s));
if (die) process.kill(process.ppid, "SIGKILL");
`;

const { repoRoot } = layout();

/** A GitHub with these ready pull requests, and `gate batch` to run against it as often as the test wants. */
function github(ready: number[], also: Partial<State> = {}) {
  const dir = mkdtempSync(join(tmpdir(), "splice-batch-"));
  const file = join(dir, "github.json"), merge = join(dir, "merge");
  const state: State = {
    main: "main0", clash: [], flaky: false, redMain: false, branches: {}, attempts: {}, comments: [], landed: [],
    pulls: ready.map((number) => ({ number, ref: `pr${number}`, sha: `sha${number}`, state: "open", body: "", base: "main", merged: false, draft: false, red: false, named: true, gate: true })),
    ...also,
  };
  writeFileSync(file, JSON.stringify(state));
  for (const [path, text] of [[join(dir, "gh"), GH], [merge, LAND]] as const) { writeFileSync(path, text); chmodSync(path, 0o755); }
  const run = (...args: string[]) => {
    const proc = Bun.spawnSync([process.execPath, join(repoRoot, "tools/gate/index.ts"), "batch", "--land-with", merge, "--poll-seconds", "0", ...args], {
      env: { ...process.env, PATH: `${dir}:${process.env.PATH}`, FAKE_GITHUB: file }, stdout: "pipe", stderr: "pipe",
    });
    return { exit: proc.exitCode, out: proc.stdout.toString() + proc.stderr.toString() };
  };
  return { run, now: () => JSON.parse(readFileSync(file, "utf8")) as State,
    change: (edit: (now: State) => void) => { const now = JSON.parse(readFileSync(file, "utf8")) as State; edit(now); writeFileSync(file, JSON.stringify(now)); }, remove: () => rmSync(dir, { recursive: true }) };
}

test("pull requests that pass together land in order after one run, and leave nothing temporary behind", () => {
  const hub = github([12, 3, 7], { flaky: true });
  hub.run();
  const now = hub.now();
  expect(now.landed).toEqual([3, 7, 12]);
  expect(now.pulls.filter((pull) => pull.number >= 900)).toHaveLength(1);
  expect(now.pulls.filter((pull) => pull.state === "open")).toEqual([]);
  expect(now.branches).toEqual({});
  hub.remove();
});

test("a clash is found, the others land, and only the pull request that has to change is told with whom it clashes", () => {
  for (const clash of [[2, 9], [1, 2], [8, 9], [0, 5]]) {
    const hub = github([1, 2, 3, 4, 5, 6, 7, 8, 9], { clash: [clash] });
    hub.run();
    hub.run();
    const [partner, culprit] = clash as [number, number], now = hub.now();
    expect(now.landed, `${clash}`).toEqual([1, 2, 3, 4, 5, 6, 7, 8, 9].filter((number) => number !== culprit));
    expect(now.comments.map((comment) => comment.number)).toEqual([culprit]);
    expect(now.comments[0]!.body).toContain(partner === 0 ? "together with main as it is now" : `together with #${partner}:`);
    expect(now.comments[0]!.body).toContain("verify (gate-tests)");
    expect(now.branches).toEqual({});
    hub.remove();
  }
});

test("a run that is stopped halfway through landing is finished by the next one", () => {
  const hub = github([1, 2, 3], { dieAfterLanding: 2 });
  expect(hub.run().exit).not.toBe(0);
  expect(hub.now().landed).toEqual([1, 2]);
  hub.run();
  expect(hub.now().landed).toEqual([1, 2, 3]);
  expect(hub.now().pulls.filter((pull) => pull.number >= 900)).toHaveLength(1);
  hub.remove();
});

test("a red main blames no pull request, and says how its fix lands", () => {
  const hub = github([1, 2], { redMain: true });
  const { out } = hub.run();
  expect(out).toContain("main itself is red");
  expect(hub.now().landed).toEqual([]);
  expect(hub.now().comments).toEqual([]);
  hub.remove();
});

test("only a named commit whose checks have passed joins, and one that was left out joins again when it is named again", () => {
  const hub = github([1, 2, 3, 4], { clash: [[1, 2]] });
  hub.change((now) => { now.pulls[2]!.named = false; now.pulls[3]!.gate = false; });
  hub.run();
  expect(hub.now().landed).toEqual([1]);
  expect(hub.now().comments[0]!.body).toContain("merge.sh 2 sha2");
  hub.run();
  expect(hub.now().landed).toEqual([1]);
  // #1 was reverted, and the session names the same commit of #2 again.
  hub.change((now) => { now.clash = []; now.pulls[1]!.red = false; });
  hub.run();
  expect(hub.now().landed).toEqual([1, 2]);
  hub.remove();
});

test("--no-land tests them together and merges nothing", () => {
  const hub = github([1, 3]);
  expect(hub.run("--no-land").out).toContain("#1, #3 would land now");
  expect(hub.now().landed).toEqual([]);
  hub.remove();
});
