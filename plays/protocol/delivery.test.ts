// Independent wire minima. Do not derive these expectations from the catalog or its verifier.
import { expect, test } from "bun:test";

let inventory: ReturnType<typeof JSON.parse>;
function delivery() {
  if (inventory) return inventory;
  const result = Bun.spawnSync([process.execPath, "plays/protocol/verify.ts", "--delivery-json"]);
  if (!result.success) throw Error(result.stderr.toString());
  inventory = JSON.parse(result.stdout.toString());
  return inventory;
}
const steer = "POST /api/desktop/steer";
const inbox = "POST /api/desktop/project-inbox";
const receipt = "id target delivery reason retryAt card";
const minima: Record<string, [string, string]> = {
  [steer]: ["target id text signature session priority gatewaySignature gatewayTurn", "status delivery id target aliases gateway effect error"],
  "GET /api/desktop/steer/{id}": ["id", "id target delivery gateway"],
  "GET /hooks/steer/next": ["session turn timeout_ms", "stopTurn id text asUser confirmation"],
  "POST /hooks/steer/receipt": ["id status", "ok"],
  "POST /hooks/steer/idle": ["session turn", ""],
  "POST /hooks/steer/thread": ["session turn id refused timeout_ms", "id thread text"],
  "POST /hooks/steer/project": ["session turn event notice token thread restarted failed confirmation displaced", "token thread"],
  "POST /api/desktop/project-control": ["action chat id turn version signature", "status turn stop gatewayTurn"],
  "POST /api/desktop/project-helper": ["action main", "status thread reason retryAt threads explicitlyOff"],
  [inbox]: ["action space target session id text signature card", receipt],
  "GET /api/desktop/project-inbox/{id}": ["id", receipt],
};

test("the catalog covers the registered delivery endpoints including session hooks", async () => {
  const routes = delivery()?.routes ?? {};
  const source = await Bun.file("app/src/main/kotlin/splice/app/control/DesktopRoutes.kt").text();
  const registered = [...source.matchAll(/route\.(get|post)\("((?:\/hooks\/steer\/|\/api\/desktop\/(?:project-|steer))[^"]*)"/g)]
    .map(([, verb, path]) => verb!.toUpperCase() + " " + path);
  expect(registered.sort()).toEqual(Object.keys(minima).sort());
  expect(Object.keys(routes).sort()).toEqual(registered);
});

for (const [route, [input, output]] of Object.entries(minima)) {
  test(route + " documents authority, fields and delivery semantics", () => {
    const routes = delivery()?.routes ?? {};
    const row = routes[route];
    expect(row).toBeDefined();
    expect(row.auth).toMatch(/\S/);
    expect(row.owner).toMatch(/\S/);
    expect(row.effect).toMatch(/\S/);
    for (const [direction, names] of [["request", input], ["response", output]] as const) {
      for (const name of names.split(" ").filter(Boolean)) {
        expect(row[direction]?.[name], route + " " + direction + "." + name).toMatch(/\S+\s+\S+/);
      }
    }
  });
}

test("signatures preserve ordered values and conflict responses have distinct recovery actions", () => {
  const splice = delivery();
  const routes = splice?.routes ?? {};
  const signatures = splice?.signatures ?? {};
  expect(signatures["splice-cowork/v1"]).toEqual(["target", "id", "text"]);
  const gateway = ["target", "session", "id", "text", "priority"];
  expect(signatures["splice-cowork/v2"]).toEqual(gateway);
  expect(signatures["splice-cowork/v3"]).toEqual([...gateway, "gatewayTurn"]);
  const project = ["action", "space", "target", "session", "id", "text"];
  expect(signatures["splice-project/v1"]).toEqual(project);
  expect(signatures["splice-project-card/v1"]).toEqual([...project, "card.id", "card.revision", "card.kind", "card.choice"]);
  expect(signatures["splice-project-control/v1"]).toEqual([
    "action", "chat.space", "chat.target", "chat.session", "id", "turn", "version", "", "",
  ]);
  const conflicts = routes[steer].conflicts;
  expect(conflicts.ambiguous.match).toEqual({ status: "ambiguous", gateway: true });
  expect(conflicts.idConflict.match).toEqual({ error: "string" });
  expect(conflicts.ambiguous.action).toMatch(/\S/);
  expect(conflicts.idConflict.action).toMatch(/\S/);
  expect(conflicts.ambiguous.action).not.toBe(conflicts.idConflict.action);
});

// Resolve test names only in repository test sources, never execute paths supplied by a catalog.
function evidence(row: { tests: string[] }) {
  const tests = delivery()?.tests ?? {};
  expect(Array.isArray(row.tests)).toBe(true);
  expect(row.tests.length).toBeGreaterThan(0);
  for (const id of row.tests) expect(Object.hasOwn(tests, id), id).toBe(true);
}

test("each delivery route cites named regression evidence", async () => {
  const { routes, tests } = delivery();
  expect(Object.keys(tests).length).toBeGreaterThan(0);
  for (const [id, ref] of Object.entries(tests) as [string, { file: string; name: string }][]) {
    expect(ref.file, id).toMatch(/^(?:(?:app|features\/desktop|integrations\/providers\/antigravity)\/src\/test\/kotlin\/[\w/]+Test\.kt|tools\/cowork\/[\w-]+\.test\.ts)$/);
    expect(ref.name, id).toMatch(/\S/);
    const source = await Bun.file(ref.file).text();
    const declaration = ref.file.endsWith(".kt") ? "fun `" + ref.name + "`(" : "test(" + JSON.stringify(ref.name);
    if (ref.file.endsWith(".kt")) expect(source, id).toContain(declaration);
    else expect(["test", "linux"].some(type => source.includes(type + "(" + JSON.stringify(ref.name))), id).toBe(true);
  }
  for (const key of Object.keys(minima)) evidence(routes[key]);
});

test("P13 through P16 distinguish regression coverage from unsupported or unverified journeys", () => {
  const splice = delivery();
  const journeys = {
    P13: "active idle dormant off cowork longReply longTool attachment draft doublePress",
    P14: "completion quiet sibling widget notification",
    P15: "v1 v2 unknown competingOwners idConflict legacyTicket changedCard rollback",
    P16: "gemini gpt native",
  };
  for (const [phase, cases] of Object.entries(journeys)) {
    for (const name of cases.split(" ")) {
      const row = splice?.journeys?.[phase]?.[name];
      expect(row, phase + "." + name).toBeDefined();
      expect(["regression", "unverified", "unsupported"]).toContain(row.status);
      expect(row.scope).toMatch(/\S/);
      if (row.status === "regression") evidence(row);
    }
  }
});
