import { afterEach, expect, test } from "bun:test";
import { type ChildProcess, spawn } from "node:child_process";
import { join } from "node:path";
import { createInterface } from "node:readline";

const helpers: ChildProcess[] = [];
afterEach(() => { for (const helper of helpers.splice(0)) helper.kill(); });

/** The helper beside a clipboard that holds these formats. */
function lending(copied: Record<string, string | null>, ...options: string[]) {
  const helper = spawn(process.execPath, [join(import.meta.dir, "test/selection.js"), JSON.stringify(copied), ...options], { stdio: ["pipe", "pipe", "inherit"] });
  helpers.push(helper);
  const answers = createInterface(helper.stdout)[Symbol.asyncIterator]();
  const say = (line: object) => void helper.stdin.write(JSON.stringify(line) + "\n");
  const ask = async (line: object): Promise<string> => { say(line); return String((await answers.next()).value); };
  return { say, ask, pasted: async () => JSON.parse(await ask({ paste: true })) };
}
const asText = (text: string) => ({ "text/plain;charset=utf-8": text, "text/plain": text, UTF8_STRING: text });
const copied = { "text/plain": "Olá", "text/html": "<b>Olá</b>" };

test("the clipboard is lent piece by piece and given back in every format it had", async () => {
  const { ask, pasted } = lending(copied);
  for (const piece of ["one ", "two"]) {
    expect(await ask({ text: piece })).toBe("ok");
    expect(await pasted()).toEqual(asText(piece));
  }
  expect(await ask({ back: true })).toBe("ok");
  expect(await pasted()).toEqual(copied);
});

test("where one format of a copy can't be read, the copy is left as it is and nothing is lent", async () => {
  const stuck = { "text/plain": "Olá", "text/html": null };
  const { ask, pasted } = lending(stuck);
  expect(await ask({ text: "one" })).toBe("unread");
  expect(await pasted()).toEqual(stuck);
  expect(await ask({ back: true })).toBe("ok");
  expect(await pasted()).toEqual(stuck);

  const discarding = lending(stuck, "replace");
  expect(await discarding.ask({ text: "one" })).toBe("ok");
  expect(await discarding.pasted()).toEqual(asText("one"));
  expect(await discarding.ask({ back: true })).toBe("ok");
  expect(await discarding.pasted()).toEqual({ "text/plain": "Olá" });
});

test("what a person copies between two pieces stays, and ends the loan", async () => {
  const { say, ask, pasted } = lending(copied);
  expect(await ask({ text: "one " })).toBe("ok");
  const newer = { "text/plain": "newer" };
  say({ copy: newer });
  expect(await ask({ text: "two" })).toBe("taken");
  expect(await pasted()).toEqual(newer);
  expect(await ask({ back: true })).toBe("ok");
  expect(await pasted()).toEqual(newer);
});
