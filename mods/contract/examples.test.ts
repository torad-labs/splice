// Every JSON example of the mod contract, and every JSON file of the example mod, is checked against
// its declaration in index.ts by the TypeScript compiler: each file becomes `const x: T = <json>;`,
// so a misspelled field, a missing one or a value outside its set is a type error and fails here.
import { describe, expect, test } from "bun:test";
import { existsSync, readFileSync, statSync } from "node:fs";
import { join } from "node:path";
import ts from "typescript";
import type {
  EventName, Handler, Handle, HooksFile, Json, ModManifest, On, Register, SessionStart, ToolMeta,
} from "./index.ts";

const here = import.meta.dir;
const contract = join(here, "index.ts");
const mod = join(here, "..", "example");
/** A mod whose manifest uses every field. */
const support = join(here, "examples", "support");

/** Each JSON file and the declaration it must satisfy. */
const cases: ReadonlyArray<readonly [file: string, type: string]> = [
  [join(here, "examples/mod.json"), "ModManifest"],
  [join(here, "examples/hooks.json"), "HooksFile"],
  [join(here, "examples/mod-catalog.json"), "ModCatalogResponse"],
  [join(here, "examples/sessions-list-response.json"), "SessionsListResponse"],
  [join(here, "examples/session-row.json"), "HostSessionRow"],
  [join(here, "examples/mod-row.json"), "ModSessionRow"],
  [join(here, "examples/mod-start.json"), "ModStart"],
  [join(here, "examples/mod-stop.json"), "ModStop"],
  [join(here, "examples/turn-start.json"), "TurnStart"],
  [join(here, "examples/request-send.json"), "RequestSend"],
  [join(here, "examples/request-tagged.json"), "RequestTagged"],
  [join(here, "examples/response-receive.json"), "ResponseReceive"],
  [join(here, "examples/stream-event.json"), "StreamEvent"],
  [join(here, "examples/tool-call.json"), "ToolCall"],
  [join(here, "examples/turn-complete.json"), "TurnComplete"],
  [join(here, "examples/session-start.json"), "SessionStart"],
  [join(here, "examples/session-end.json"), "SessionEnd"],
  [join(here, "examples/ui-render-request.json"), "UiRenderRequest"],
  [join(here, "examples/ui-render-row-request.json"), "UiRenderRequest"],
  [join(here, "examples/ui-render-view-request.json"), "UiRenderRequest"],
  [join(here, "examples/ui-render-answer.json"), "UiRenderAnswer"],
  [join(here, "examples/tool-definition.json"), "ToolDefinition"],
  [join(here, "examples/tool-result.json"), "ToolResult"],
  [join(mod, ".splice-mod/mod.json"), "ModManifest"],
  [join(mod, "hooks/hooks.json"), "HooksFile"],
  [join(mod, "tools/resolve.json"), "ToolInputSchema"],
  [join(mod, "tools/resolve.meta.json"), "ToolMeta"],
  [join(mod, "tools/board.json"), "ToolInputSchema"],
  [join(mod, "tools/board.meta.json"), "ToolMeta"],
  [join(support, ".splice-mod/mod.json"), "ModManifest"],
  [join(support, "hooks/hooks.json"), "HooksFile"],
  ...["hours", "handover", "lookup_order", "weekly_report"]
    .map(name => [join(support, `tools/${name}.json`), "ToolInputSchema"] as const),
];

const strict: ts.CompilerOptions = {
  strict: true,
  noEmit: true,
  target: ts.ScriptTarget.ESNext,
  module: ts.ModuleKind.Preserve,
  moduleResolution: ts.ModuleResolutionKind.Bundler,
  allowImportingTsExtensions: true,
  types: [],
  skipLibCheck: true,
};

/** Type errors of `const x: <type> = <json>;` compiled beside the contract. */
function errors(type: string, json: string): string[] {
  const probe = join(here, "__probe__.ts");
  const source = `import type * as Contract from "./index.ts";\nexport const x: Contract.${type} = ${json};\n`;
  const host = ts.createCompilerHost(strict);
  const read = host.getSourceFile.bind(host);
  host.getSourceFile = (name, version, ...rest) =>
    name === probe ? ts.createSourceFile(name, source, version) : read(name, version, ...rest);
  const program = ts.createProgram([probe, contract], strict, host);
  return ts
    .getPreEmitDiagnostics(program)
    .map((d) => ts.flattenDiagnosticMessageText(d.messageText, "\n"));
}

describe("every example satisfies its declaration", () => {
  for (const [file, type] of cases) {
    test(`${file.slice(here.length - "contract".length)} is a ${type}`, () => {
      expect(errors(type, readFileSync(file, "utf8"))).toEqual([]);
    });
  }
});

describe("a wrong field in an example is a type error", () => {
  const row = join(here, "examples/mod-row.json");
  const manifest = join(support, ".splice-mod/mod.json");
  const wrong: ReadonlyArray<readonly [what: string, file: string, type: string, from: string, to: string]> = [
    ["a status outside the shared set", row, "SessionRow", '"waiting"', '"blocked"'],
    ["an event the contract does not have", manifest, "ModManifest", '"request.send"', '"request.sent"'],
    ["a failure rule outside open and closed", manifest, "ModManifest", '"closed"', '"maybe"'],
    ["a flow that does not exist", manifest, "ModManifest", '"pause"', '"later"'],
    ["a setting of an unknown type", manifest, "ModManifest", '"number"', '"amount"'],
    ["a key where a secret setting is named", manifest, "ModManifest", '"${config.orders_key}"', '"a-key"'],
    ["Splice's settings on a tool the harness answers", manifest, "ModManifest",
      '"answered_by": "harness"', '"answered_by": "harness", "flow": "pause"'],
    ["a capability that does not exist", manifest, "ModManifest", '"use-secrets"', '"use-keys"'],
  ];
  for (const [what, file, type, from, to] of wrong) {
    test(what, () => {
      const json = readFileSync(file, "utf8");
      expect(json).toContain(from);
      expect(errors(type, json.replace(from, () => to)).length).toBeGreaterThan(0);
    });
  }
});

function readJson<T>(file: string): T {
  return JSON.parse(readFileSync(file, "utf8")) as T;
}

/** Every object under a `labels` key, wherever it sits in a JSON value. */
function labelSets(value: unknown, found: Record<string, unknown>[] = []): Record<string, unknown>[] {
  if (Array.isArray(value)) for (const item of value) labelSets(item, found);
  else if (value !== null && typeof value === "object") {
    for (const [key, child] of Object.entries(value)) {
      if (key === "labels" && child !== null && typeof child === "object" && !Array.isArray(child)) {
        found.push(child as Record<string, unknown>);
      }
      labelSets(child, found);
    }
  }
  return found;
}

describe("labels in every example follow the label rules", () => {
  // The rules are on `Labels` in index.ts: a lowercased key of 1-32 characters, a value of at most 256 bytes
  // with no control characters, at most 16 labels.
  for (const [file] of cases) {
    const sets = labelSets(readJson(file));
    if (sets.length === 0) continue;
    test(`${file.slice(here.length - "contract".length)}`, () => {
      for (const labels of sets) {
        expect(Object.keys(labels).length).toBeLessThanOrEqual(16);
        for (const [key, value] of Object.entries(labels)) {
          expect(key).toMatch(/^[a-z][a-z0-9_]{0,31}$/);
          expect(typeof value).toBe("string");
          expect(Buffer.byteLength(value as string)).toBeLessThanOrEqual(256);
          expect(value as string).not.toMatch(/\p{Cc}/u);
        }
      }
    });
  }
});

describe("the example mod", () => {
  const manifest = readJson<ModManifest>(join(mod, ".splice-mod/mod.json"));
  const hooks = readJson<HooksFile>(join(mod, "hooks/hooks.json"));
  const modules = hooks.modules.map((module) => join(mod, "hooks", module));
  const supported = readJson<HooksFile>(join(support, "hooks/hooks.json")).modules.map((module) => join(support, "hooks", module));

  test("the declared hook modules exist and compile against the contract", () => {
    expect(modules.length).toBeGreaterThan(0);
    const all = [...modules, ...supported];
    for (const module of all) expect(statSync(module).isFile()).toBe(true);
    const program = ts.createProgram(all, { ...strict, lib: ["lib.esnext.d.ts"] });
    const found = ts.getPreEmitDiagnostics(program).map((d) => ts.flattenDiagnosticMessageText(d.messageText, "\n"));
    expect(found).toEqual([]);
  });

  test("the review row's actions use declared app-only tools on the example's own server", async () => {
    const start: Handler<"session.start">[] = [];
    const list: Handler<"sessions.list">[] = [];
    // This test drives just the two hooks involved in producing a review row, not the runner.
    const on: On<"serve"> = (event: EventName, handler: unknown) => {
      if (event === "session.start") start.push(handler as Handler<"session.start">);
      if (event === "sessions.list") list.push(handler as Handler<"sessions.list">);
      return { catch() { return this; } };
    };
    for (const module of modules) {
      const { register } = await import(module) as { register: Register<"serve"> };
      register(on);
    }

    const store = new Map<string, Json>();
    const handle: Handle = {
      store: {
        get: async (key) => store.get(key),
        set: async (key, value) => { store.set(key, value); },
        delete: async (key) => { store.delete(key); },
        list: async (prefix = "") => [...store.keys()].filter((key) => key.startsWith(prefix)),
      },
      sessions: { list: async () => [], invalidate: () => {} },
      clock: { now: Date.now, after: () => { throw new Error("this example does not schedule work"); } },
      log: () => {},
      ui: { respond: () => { throw new Error("this test does not call the board tool"); } },
    };
    const session = readJson<SessionStart>(join(here, "examples/session-start.json"));
    const startChain = start.reduceRight<Parameters<Handler<"session.start">>[2]>(
      (next, handler) => (event) => handler(handle, event, next), async () => {},
    );
    const listChain = list.reduceRight<Parameters<Handler<"sessions.list">>[2]>(
      (next, handler) => (event) => handler(handle, event, next), async () => [],
    );
    await startChain(session);
    const rows = await listChain({ surface: "console", allRows: true });
    expect(rows).toHaveLength(1);
    const row = rows[0]!;
    expect(row.mod).toBe(manifest.name);
    expect(row.id.startsWith(`${manifest.name}:`)).toBe(true);
    const actions = row.actions ?? [];
    expect(actions.length).toBeGreaterThan(0);
    for (const action of actions) {
      expect(manifest.tools ?? []).toContain(action.tool);
      const file = join(mod, `tools/${action.tool}.meta.json`);
      const meta = existsSync(file) ? readJson<ToolMeta>(file) : undefined;
      expect(meta?.ui?.visibility ?? ["model", "app"]).toEqual(["app"]);
    }
  });
});
