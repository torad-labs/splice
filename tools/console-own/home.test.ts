// console-own keeps to a home of its own: a home whose path would resolve into the person's own Splice or Claude Code
// is refused before anything is written there, a home is made directly under /tmp, and `down` removes nothing but a
// console-own home.
import { afterAll, expect, test } from "bun:test";
import { spawn, spawnSync } from "node:child_process";
import { cpSync, existsSync, mkdirSync, mkdtempSync, readdirSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { basename, join } from "node:path";
import { layout } from "../gate/src/lib/repo.ts";
import { homeAt, makeHome, PREFIX, refuseForeign, TMP } from "./home.ts";

const made: string[] = [];
afterAll(() => {
  for (const d of made) rmSync(d, { recursive: true, force: true });
});

test("a home whose folder resolves into the person's own Claude Code is refused", () => {
  const dir = mkdtempSync(join(TMP, PREFIX));
  made.push(dir);
  const link = join(dir, "home");
  // The link's target must exist for the guard to see where it resolves. It is a made-up account home under this
  // test's own folder: this test once made ~/.claude in the real home of whoever ran it, to have something to
  // point at.
  const account = join(dir, "account");
  mkdirSync(join(account, ".claude"), { recursive: true });
  symlinkSync(join(account, ".claude"), link);
  expect(() => refuseForeign(homeAt(link), account)).toThrow(/belongs to the person's own setup/);
});

const down = (home: string, path = process.env.PATH) =>
  spawnSync(process.execPath, ["tools/console-own", "down", home], { cwd: layout().repoRoot, env: { ...process.env, PATH: path }, encoding: "utf8" });

test("a home of its own is made directly under /tmp", () => {
  const h = makeHome();
  made.push(h.root);
  expect(h.root.startsWith(`${TMP}/${PREFIX}`)).toBe(true);
  expect(existsSync(h.state)).toBe(true);
});

test("a home under the per-user temp folder is refused, and a refused home leaves no folder behind", () => {
  expect(() => refuseForeign(homeAt(join(homedir(), "Library", "Caches", `${PREFIX}made-up`)))).toThrow(/is outside \/tmp/);
  const outside = mkdtempSync("/var/tmp/console-own-outside-");
  const dir = mkdtempSync(join(TMP, "console-own-refused-"));
  made.push(outside, dir);
  symlinkSync(outside, join(dir, "out"));
  expect(() => makeHome(`${basename(dir)}/out/home-`)).toThrow(/is outside \/tmp/);
  expect(readdirSync(outside)).toEqual([]);
});

test("down removes only a console-own home", () => {
  const other = mkdtempSync(join(TMP, "not-console-own-"));
  made.push(other);
  // folders with the prefix that no console-own made: someone's own notes, and a copy of a home
  const notes = mkdtempSync(join(TMP, PREFIX));
  writeFileSync(join(notes, "notes.txt"), "kept");
  const h = makeHome();
  const copy = `${h.root}-copy`;
  cpSync(h.root, copy, { recursive: true });
  made.push(notes, h.root, copy);
  for (const kept of [other, notes, copy]) {
    const r = down(kept);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain("is not a console-own home");
    expect(existsSync(kept)).toBe(true);
  }
});

test("down keeps a home whose processes ps could not list, and removes it once ps can", async () => {
  const h = makeHome();
  const bin = mkdtempSync(join(TMP, "console-own-ps-"));
  made.push(h.root, bin);
  writeFileSync(join(bin, "ps"), "#!/bin/sh\necho made-up ps failure >&2\nexit 1\n", { mode: 0o755 });
  // bun, not sleep: macOS shows no environment for a program of its own
  const running = spawn(process.execPath, ["-e", "setTimeout(() => {}, 300_000)"], { env: { PATH: process.env.PATH, SPLICE_STATE_DIR: h.state }, stdio: "ignore" });
  const gone = new Promise<string | null>((done) => running.once("exit", (_code, signal) => done(signal)));
  try {
    const failed = down(h.root, `${bin}:${process.env.PATH}`);
    expect(failed.status).toBe(1);
    expect(failed.stderr).toContain("made-up ps failure");
    expect(existsSync(h.root)).toBe(true);
    expect(running.exitCode ?? running.signalCode).toBeNull();
    const stopped = down(h.root);
    expect(stopped.stderr).toBe("");
    expect(stopped.status).toBe(0);
    expect(existsSync(h.root)).toBe(false);
    expect(await gone).toBe("SIGTERM");
  } finally {
    running.kill("SIGKILL");
  }
});
