// modes-boot: splice checks every mode it carries and every `[modes.<name>]` table at boot. A wrong part is off and
// said, and the rest runs (0.8.0): a mode whose folder is broken (a tool without its description file, a server another
// mode has, a schema that is not an object) is not served, a table with a wrong key or value turns its mode off, and a
// table naming no mode or a head splice.toml does not declare sets nothing. Every one is said at once in the daemon
// log, `splice status`, `splice doctor` and `splice check-config`. No finding quotes a value. A mode of kind "mcp"
// and a well-formed table boot.

import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { KEYS, Provider, first, head } from "../harness/lib/capability.ts";
import { Splice, freePort, mockHead } from "../server/lib/harness.ts";
import { expectTold } from "../server/lib/off.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { launch } from "../speed/lib/session.ts";
import { Tree, modesTable, requireTemplate } from "./lib/modes.ts";

const LONG = 3_600_000;

let up: Upstream;

beforeAll(() => {
  requireTemplate();
  up = new Upstream("astra", "astra-large").start();
});

afterAll(() => up?.stop());

const astra = async () => mockHead({ key: "astra", command: "claude-astra", port: await freePort(), url: up.url, model: "astra-large" });

interface Listed {
  name: string;
  heads: Record<string, { on: boolean }>;
}

const listed = async (s: Splice) => ((await (await s.api("/api/modes")).json()) as { modes: Listed[] }).modes;

describe("modes-boot: splice.toml", () => {
  test("a well-formed [modes.template] boots", async () => {
    const s = await Splice.boot((await astra()) + modesTable("template", "on = true", "heads = { astra = true }"));
    await s.dispose();
  }, 300_000);

  test("a table naming no mode, an unknown key, a wrong type and an undeclared head are left out and said, all at once, quoting no value", async () => {
    const s = await Splice.boot(
      (await astra()) + modesTable("ghost", "on = true") + modesTable("template", 'on = "certainly"', 'colour = "vermilion"', "heads = { astra = true, nohead = true }"),
    );
    try {
      // a switch nobody can read is never on: the head the table names is off with it
      const template = (await listed(s)).find((m) => m.name === "template")!;
      expect(template.heads.astra!.on).toBe(false);
      const places = expectTold(
        s,
        ["modes.ghost", "names no mode"],
        ["template", "off", "colour"],
        ["template", "off", "on is not true or false"],
        ["nohead", "no provider"],
      );
      expect(Object.values(places).flat().filter((l) => l.includes("certainly") || l.includes("vermilion")), "no finding quotes a value").toEqual([]);
    } finally {
      await s.dispose();
    }
  }, 300_000);
});

describe("modes-boot: the modes splice carries", () => {
  let tree: Tree;

  beforeAll(() => {
    tree = Tree.make();
    tree.copyMode("template", "echo");
    tree.edit("modes/echo/mode.toml", (t) => t.replace(/^on\s*=.*$/m, "on = true"));
    tree.copyMode("template", "sketch");
    tree.edit("modes/sketch/mode.toml", (t) => t.replace(/^kind\s*=.*$/m, 'kind = "mcp"'));
    tree.edit("modes/sketch/mode.toml", (t) => `${t}\n[[resources]]\nuri = "ui://sketch/app.html"\nmimeType = "text/html;profile=mcp-app"\nfile = "app.html"\n`);
    tree.write("modes/sketch/resources/app.html", "<!doctype html><title>app</title>\n");
    tree.commit("echo and sketch");
  }, LONG);

  afterAll(() => tree?.dispose());

  test("a door mode and an mcp mode that are whole boot", async () => {
    tree.jar();
    const H = await tree.harness();
    const s = await H.Splice.boot(await astra());
    await s.dispose();
  }, LONG);

  test("broken modes are not served, each said with what is wrong, all at once, and the whole ones are", async () => {
    tree.copyMode("template", "nofiles");
    tree.remove("modes/nofiles/tools/say_back.md");
    tree.copyMode("template", "twin");
    tree.edit("modes/twin/mode.toml", (t) => t.replace(/^server\s*=.*$/m, 'server = "echo"'));
    tree.copyMode("template", "badschema");
    tree.write("modes/badschema/tools/say_back.json", '"a string, not an object"\n');
    const provider = new Provider("the provider").start();
    try {
      tree.jar();
      const H = await tree.harness();
      // twin is switched on: off for its fault, it must still offer nothing
      const s = await H.Splice.boot(head({ key: "astra", command: "claude-astra", port: await freePort(), url: provider.url }) + modesTable("twin", "on = true"), KEYS);
      try {
        const names = (await listed(s)).map((m) => m.name);
        expect(names).toContain("echo");
        expect(names.filter((n) => ["nofiles", "twin", "badschema"].includes(n))).toEqual([]);
        const { session, sent } = await first(await launch(s, "claude-astra"), "Plan the move.");
        expect(sent.status).toBe(200);
        const offered = (provider.of(session).at(-1)!.body.tools as { name: string }[]).map((t) => t.name);
        expect(offered.filter((n) => n.endsWith("__say_back"))).toEqual(["mcp__echo__say_back"]);
        expectTold(
          s,
          ["nofiles", "off", "say_back.md"],
          ["twin", "off", "server echo is also mode echo's server"],
          ["badschema", "off", "say_back.json"],
        );
      } finally {
        await s.dispose();
      }
    } finally {
      provider.stop();
      tree.restore();
    }
  }, LONG);
});
