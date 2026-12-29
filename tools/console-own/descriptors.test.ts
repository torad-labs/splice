// Starting a console-own Splice leaves no file open behind it: not the `claude` commands it looks through for Claude Code
// itself, nor the log it hands the stand-in upstream. Each start runs in a process of its own, which then says which of
// those files it still holds.
import { afterAll, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { TMP } from "./home.ts";

const dir = mkdtempSync(join(TMP, "console-own-descriptors-"));
afterAll(() => rmSync(dir, { recursive: true, force: true }));

/** Runs [body], with a home h, in a process whose PATH starts with [path], and answers the JSON it prints. held(files)
 *  there is which of [files] the process still has open. */
function run(body: string, path: string[] = []): unknown {
  const script = join(mkdtempSync(join(dir, "run-")), "run.ts");
  writeFileSync(script, `
import { fstatSync, rmSync, statSync } from "node:fs";
import { join } from "node:path";
import { makeHome, pidsOf } from ${JSON.stringify(join(import.meta.dir, "home.ts"))};
import { startProbe } from ${JSON.stringify(join(import.meta.dir, "probe.ts"))};
import { Daemon, standIn } from ${JSON.stringify(join(import.meta.dir, "splice.ts"))};
const held = (files) => files.filter((file) => {
  const { dev, ino } = statSync(file);
  for (let fd = 0; fd < 256; fd++) {
    try {
      const open = fstatSync(fd);
      if (open.dev === dev && open.ino === ino) return true;
    } catch (err) {
      if (err.code !== "EBADF") throw err;
    }
  }
  return false;
});
const h = makeHome();
try {
${body}
} finally {
  for (const pid of pidsOf(h)) process.kill(pid, "SIGKILL");
  rmSync(h.root, { recursive: true, force: true });
}
`);
  const env: NodeJS.ProcessEnv = { ...process.env, PATH: [...path, process.env.PATH].join(":") };
  delete env.CONSOLE_OWN_CLAUDE;
  const r = spawnSync(process.execPath, [script], { env, encoding: "utf8" });
  if (r.status !== 0) throw new Error(`the run failed: ${r.stderr}`);
  return JSON.parse(r.stdout);
}

test("looking for Claude Code closes every launcher it reads on the way", () => {
  const command = (folder: string, name: string, text: string) => {
    mkdirSync(join(dir, folder), { recursive: true });
    writeFileSync(join(dir, folder, name), text, { mode: 0o755 });
    return join(dir, folder);
  };
  const path = [
    command("first", "claude", "#!/bin/sh\nexec splice-launch claude\n"),
    command("second", "claude", "#!/bin/sh\nexec splice-launch claude\n"),
    command("third", "claude", "#!/bin/sh\necho made-up claude\n"),
  ];
  // a tmux that starts nothing, so the probe stops once it has linked the Claude Code it found
  command("first", "tmux", "#!/bin/sh\necho made-up tmux failure >&2\nexit 1\n");
  const files = path.map((folder) => join(folder, "claude"));
  expect(run(`
  const said = await startProbe(new Daemon(h, 1), "claude-acme").catch((err) => err.message);
  console.log(JSON.stringify({ said, linked: await Bun.file(join(h.bin, "claude")).text(), held: held(${JSON.stringify(files)}) }));
`, path)).toEqual({
    said: "tmux did not start the probe session: made-up tmux failure\n",
    linked: "#!/bin/sh\necho made-up claude\n",
    held: [],
  });
});

test("starting the stand-in closes the log it writes, and the stand-in answers", () => {
  expect(run(`
  const url = await standIn(h);
  const r = await fetch(url + "/v1/chat/completions", { method: "POST", headers: { authorization: "Bearer mock-chat-key", "content-type": "application/json" },
    body: JSON.stringify({ model: "mock-chat", messages: [{ role: "user", content: "Hello" }] }) });
  console.log(JSON.stringify({ status: r.status, held: held([join(h.root, "standin.out")]) }));
`)).toEqual({ status: 200, held: [] });
});
