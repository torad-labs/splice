// The shell of steps no pull request runs (a release, a promotion, the live probe, issue triage), run here with the
// network and git answering from stand-ins on PATH.
import { afterAll, expect, test } from "bun:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();
const scratch = mkdtempSync(join(tmpdir(), "workflow-steps-"));
afterAll(() => rmSync(scratch, { recursive: true, force: true }));

function step(file: string, job: string, name: string): string {
  const workflow = Bun.YAML.parse(readFileSync(join(repoRoot, ".github/workflows", file), "utf8")) as {
    jobs: Record<string, { steps: { name?: string; run?: string }[] }>;
  };
  return workflow.jobs[job]!.steps.find((s) => s.name === name)!.run!;
}

/** Runs [script] as a runner does, with each of [commands] a shell script of that name ahead of the real one. */
function run(script: string, commands: Record<string, string>, stdin = "") {
  const dir = mkdtempSync(join(scratch, "run-"));
  for (const [name, body] of Object.entries(commands)) writeFileSync(join(dir, name), `#!/bin/bash\n${body}\n`, { mode: 0o755 });
  const output = join(dir, "output");
  writeFileSync(output, "");
  const ran = Bun.spawnSync(["bash", "-eo", "pipefail", "-c", script], {
    cwd: repoRoot,
    env: { ...process.env, PATH: `${dir}:${process.env.PATH}`, HOME: dir, GITHUB_OUTPUT: output, OPENROUTER_API_KEY: "stand-in" },
    stdin: Buffer.from(stdin),
  });
  return { exit: ran.exitCode, stdout: ran.stdout.toString(), said: `${ran.stdout}${ran.stderr}`, output: readFileSync(output, "utf8") };
}

const NOTHING_PUBLISHED = { curl: "echo '[]'" };
const LOOKUPS = [
  { file: "release.yml", job: "preflight", name: "resolve release version" },
  { file: "promotion-check.yml", job: "version-not-yet-released", name: "the promoted version must not already be released" },
];

for (const { file, job, name } of LOOKUPS) {
  test(`${file} goes on only when git says the tag is absent`, () => {
    const lookup = (exit: number) => run(step(file, job, name), { ...NOTHING_PUBLISHED, git: `exit ${exit}` });
    expect(lookup(2).exit).toBe(0);

    const taken = lookup(0);
    expect(taken.exit).toBe(1);
    expect(taken.said).toContain("already exists");

    const unanswered = lookup(128);
    expect(unanswered.exit).toBe(1);
    expect(unanswered.said).toContain("could not look up tag");
    expect(unanswered.output).toBe("");
  });
}

test("the live probe waits for a daemon that answers 200, not for any answer", () => {
  const start = step("live-probe.yml", "probe", "Start splice daemon");
  // Like curl without --fail: any HTTP answer is a success, and -w prints its status.
  const answering = (status: number) =>
    run(start, { java: "exit 0", sleep: "exit 0", curl: `case "$*" in *http_code*) printf ${status} ;; esac` });
  expect(answering(200).exit).toBe(0);
  expect(answering(503).exit).toBe(1);
});

test("issue triage reads labels out of any reply and gives none for a malformed one", () => {
  const labels = (content: string) => {
    const reply = JSON.stringify({ choices: [{ message: { content } }] });
    const ran = run(".github/scripts/triage/classify.sh", { curl: `cat <<'REPLY'\n${reply}\nREPLY` },
      JSON.stringify({ title: "t", body: "b", labels: [] }));
    expect(ran.exit, `${content}: ${ran.said}`).toBe(0);
    return ran.stdout.trim();
  };
  expect(labels('{"labels":["gateway","bug","not-a-label",7]}')).toBe("bug,gateway");
  expect(labels('Sure: {"labels":["bug"]} is my answer')).toBe("bug");
  expect(labels('```json\n{"labels":["ci"]}\n```')).toBe("ci");
  for (const malformed of ['{"labels":1}', '{"labels":{"a":"bug"}}', '["bug"]', '"bug"', "1", "no idea", "Sure: {labels}"]) {
    expect(labels(malformed), malformed).toBe("");
  }
});
