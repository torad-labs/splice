// The runners the frozen cases share, run as processes on small case folders of their own: check.sh holds a folder to
// what its run.sh said and how it ended, and desktop-lib/run.sh reports each case of a cases.ts, whose helpers read a
// launch and a picker as Claude Code reads them.

import { afterAll, beforeAll, expect, setDefaultTimeout, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { jar } from "../checks/server/lib/harness.ts";

setDefaultTimeout(120_000);

const HERE = import.meta.dir;
let dir: string;

beforeAll(() => {
  dir = mkdtempSync(join(tmpdir(), "campaign-cases-"));
  // desktop-lib's runner asks for the built splice before its first case
  jar();
}, 1_800_000);

afterAll(() => rmSync(dir, { recursive: true, force: true }));

/** check.sh on a folder `name` made of `files`. */
function checked(name: string, files: Record<string, string>): { code: number | null; out: string } {
  const folder = join(dir, name);
  mkdirSync(folder);
  for (const [file, text] of Object.entries(files)) writeFileSync(join(folder, file), text);
  const r = spawnSync("sh", [join(HERE, "check.sh"), folder], { encoding: "utf8" });
  return { code: r.status, out: r.stdout };
}

test("a folder that keeps a count alone passes only when its run.sh ends with 0", () => {
  expect(checked("ended", { count: "1\n", "run.sh": "echo 'PASS x'\n" })).toEqual({ code: 0, out: "all 1 cases pass\n" });
  const broken = checked("broke", { count: "1\n", "run.sh": "echo 'PASS x'\nexit 7\n" });
  expect(broken.code).toBe(1);
  expect(broken.out).toStartWith("run.sh exited 7:");
});

test("a case that rejects with no reason fails, and the cases after it still run", () => {
  const folder = join(dir, "rejects");
  mkdirSync(folder);
  writeFileSync(join(folder, "names"), "it rejects\nit passes\n");
  writeFileSync(
    join(folder, "cases.ts"),
    `import { check, run } from ${JSON.stringify(join(HERE, "desktop-lib/cases.ts"))};
check("it rejects", () => Promise.reject());
check("it passes", () => {});
await run(async () => {});
`,
  );
  const r = spawnSync("sh", [join(HERE, "desktop-lib/run.sh"), folder], { encoding: "utf8" });
  expect(r.stdout).toBe("FAIL it rejects: undefined\nPASS it passes\n");
});

test("a launch's overlay outranks its folder's settings, and a picker's rows are its options", () => {
  const home = join(dir, "home");
  mkdirSync(home);
  writeFileSync(join(home, "settings.json"), JSON.stringify({ apiKeyHelper: "echo retired", env: { KEPT: "file", MOVED: "file" } }));
  const script = join(dir, "launch.ts");
  // the daemon's answer to a launch in gateway mode: the folder keeps its key helper, and the overlay sets it aside
  writeFileSync(
    script,
    `import { launch, rowsOf, turnKey } from ${JSON.stringify(join(HERE, "desktop-lib/door.ts"))};
const home = ${JSON.stringify(home)};
const recipe = {
  argv: ["--settings", JSON.stringify({ apiKeyHelper: "", env: { MOVED: "overlay" } })],
  env: { CLAUDE_CONFIG_DIR: home, ANTHROPIC_AUTH_TOKEN: "the-gateway-key" },
  unset: [],
};
const daemon = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: () => Response.json(recipe) });
const s = { home, env: () => ({}), api: (path: string, init: RequestInit) => fetch(new URL(path, daemon.url), init) };
const l = await launch(s as never, "claude-astra");
console.log(JSON.stringify({ key: turnKey(l), env: l.settings.env, junk: rowsOf({ junk: [{ model: "x" }] }), options: rowsOf({ options: [{ model: "y" }] }) }));
daemon.stop(true);
`,
  );
  const r = spawnSync("bun", [script], { encoding: "utf8" });
  expect(JSON.parse(r.stdout)).toEqual({ key: "the-gateway-key", env: { KEPT: "file", MOVED: "overlay" }, junk: [], options: [{ model: "y" }] });
});
