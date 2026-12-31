// Run from either repository root with Bun. No provider or desktop is launched.
// The companion JSON is data. Never import code or read paths named by a schema.
import acp from "./acp.json" with { type: "json" };
import agy from "./agy.json" with { type: "json" };
import desktop from "./claude-desktop.json" with { type: "json" };
import map from "./mapping.json" with { type: "json" };

function requireThat(ok: boolean, message: string): asserts ok {
  if (!ok) throw new Error(message);
}

const names = Object.keys;
function same(label: string, source: readonly string[], target: readonly string[]) {
  const expected = new Set(source);
  const actual = new Set(target);
  requireThat(
    expected.size === source.length && actual.size === target.length,
    label + " contains a duplicate",
  );
  const missing = source.filter((key) => !actual.has(key));
  const extra = target.filter((key) => !expected.has(key));
  requireThat(
    !missing.length && !extra.length,
    label + " missing [" + missing.join(", ") + "] extra [" + extra.join(", ") + "]",
  );
}
function requireSubset(label: string, keys: readonly string[], roster: ReadonlySet<string>) {
  for (const key of keys) requireThat(roster.has(key), label + " references unknown " + key);
}

function resolve(root: unknown, ref: string) {
  requireThat(ref.startsWith("#/"), "Non-local reference " + ref);
  let cursor: unknown = root;
  for (const segment of ref.slice(2).split("/")) {
    const key = segment.replaceAll("~1", "/").replaceAll("~0", "~");
    requireThat(
      cursor !== null && typeof cursor === "object" && Object.hasOwn(cursor, key),
      "Broken protocol reference " + ref,
    );
    cursor = Reflect.get(cursor, key);
  }
  return cursor;
}
function checkLinks(root: unknown, node: unknown) {
  if (!node || typeof node !== "object") return;
  for (const [key, child] of Object.entries(node)) {
    if (key === "$ref") resolve(root, child);
    else checkLinks(root, child);
  }
}
for (const [key, digest] of Object.entries(map.inputs)) {
  requireThat(["claude-desktop", "acp", "agy"].includes(key), "Unknown input " + key);
  const data = await Bun.file(import.meta.dir + "/" + key + ".json").arrayBuffer();
  const actual = new Bun.CryptoHasher("sha256").update(data).digest("hex");
  requireThat(digest === actual, "Stale mapping for " + key);
}
same("pinned sources", ["claude-desktop", "acp", "agy"], names(map.inputs));
same("Desktop → Code", names(desktop.toCode.messages), names(map.messages));
same("Code → Desktop", names(desktop.toDesktop.messages), names(map.frames));
same(
  "Desktop request names",
  desktop.toCode.controls.map((c) => c.subtype),
  names(map.controls),
);
same(
  "callback names",
  desktop.toDesktop.controls.map((c) => c.subtype),
  names(map.reverseControls),
);
same("flags", names(desktop.launch.flags), names(map.launch));
same("capabilities", desktop.featureCandidates, names(map.desktopCapabilities));
same("notices", names(desktop.localNotices), names(map.localNotices));
same("receipts", names(desktop.responses), names(map.responses));

const v1 = acp.versions.find((v) => v.version === 1);
requireThat(v1 !== undefined, "No ACP v1");
const methods = new Set(v1.methods.map((m) => m.method));
const updates = new Set(acp.versions.flatMap((v) => names(v.sessionUpdates)));
const native = new Set([
  ...names(agy.cli.flags),
  ...agy.hooks.events.map((h) => h.event),
  ...agy.stream.events.map((e) => e.event),
]);
const controls = new Map(Object.entries(map.controls));
for (const entry of desktop.toCode.controls) {
  const row = controls.get(entry.subtype);
  requireThat(row !== undefined, "Missing route " + entry.subtype);
  same(entry.subtype + " fields", entry.namedArguments, names(row.fields));
  requireThat(Boolean(entry.evidence && names(entry.evidence).length), "No source for " + entry.subtype);
  requireThat(row.owner.length > 0 && row.effect.length > 0, "No owner or effect " + entry.subtype);
  if (row.seatd.kind === "refused" || row.seatd.kind === "nothing-to-do") {
    requireThat("boundary" in row && row.boundary.length > 0, "Missing host boundary " + entry.subtype);
  }
}
for (const key of Object.values(map.desktopCapabilities).flat()) {
  requireThat(controls.get(key)?.seatd.kind === "served", "Unsupported control advertised " + key);
}
for (const group of [map.controls, map.reverseControls, map.launch, map.frames, map.messages]) {
  for (const [key, item] of Object.entries(group)) {
    if ("acp" in item) requireSubset(key, item.acp, methods);
    if ("agy" in item) requireSubset(key, item.agy, native);
    if ("updates" in item) requireSubset(key, item.updates, updates);
  }
}
same(
  "ACP versions",
  acp.versions.map((v) => "v" + String(v.version)),
  names(map.acp),
);
const frameKeys = new Set([...names(map.frames), "extension"]);
for (const ver of acp.versions) {
  const index = Reflect.get(map.acp, "v" + String(ver.version));
  const table = new Map(Object.entries(index.methods) as [string, { receiver: string; kind: string }][]);
  same(
    "ACP methods",
    ver.methods.map((m) => m.method),
    [...table.keys()],
  );
  for (const message of ver.methods) {
    const route = table.get(message.method);
    requireThat(
      route?.kind === message.kind && route.receiver === message.receiver,
      "Wrong direction or shape " + message.method,
    );
    for (const key of message.kind === "notification" ? ["notification"] : ["request", "result"]) {
      const ref = Reflect.get(message, key);
      requireThat(typeof ref === "string", "Missing " + key + " for " + message.method);
      resolve(ver, ref);
    }
  }
  same("ACP updates", names(ver.sessionUpdates), names(index.updates));
  for (const [key, path] of Object.entries(ver.sessionUpdates)) {
    const variant = resolve(ver, path);
    requireThat(
      key === "*" || Reflect.get(Object(variant), "properties")?.sessionUpdate?.const === key,
      "Wrong variant " + key,
    );
    requireThat(frameKeys.has(index.updates[key]), "No Desktop counterpart for " + key);
  }
  same("ACP enums", names(ver.values), names(index.values));
  for (const [key, values] of Object.entries(ver.values))
    same(key, values.map(String), names(index.values[key]));
  checkLinks(ver, ver.$defs);
}
same(
  "agy ACP methods",
  [...methods],
  agy.acp.methods.map((m) => m.method),
);
for (const m of agy.acp.methods) {
  requireThat(
    v1.methods.some((x) => x.method === m.method && x.receiver === m.receiver && x.kind === m.kind),
    "Wrong agy direction " + m.method,
  );
}
same(
  "agy options",
  agy.acp.configOptions.map((o) => o.id),
  names(map.agy.options),
);
same(
  "agy extensions",
  agy.acp.extensions.map((m) => m.method),
  names(map.agy.extensions),
);
same(
  "agy stream",
  agy.stream.events.map((e) => e.event),
  names(map.agy.events),
);
same(
  "agy hook",
  agy.hooks.events.map((h) => h.event),
  names(map.agy.hooks),
);
same("agy status", names(agy.stream.status), names(map.agy.status));
same("agy counters", names(agy.stream.usage), names(map.agy.usage));
const known = new Set([
  ...frameKeys,
  ...names(map.controls),
  ...names(map.reverseControls),
  ...names(map.messages),
]);
for (const keys of [map.agy.options, map.agy.extensions, map.agy.events, map.agy.hooks])
  requireSubset("agy", Object.values(keys), known);

// A behavior change must still meet the contract from before the change. Scope to
// executable files so an independent catalog or expectation change can land by itself.
const base = Bun.env.PROTOCOL_BASE;
if (base) {
  requireThat(/^[0-9a-f]{40}$/u.test(base), "Expected the PR base commit");
  function git(...args: string[]) {
    const call = Bun.spawnSync(["git", ...args], { stdout: "pipe", stderr: "pipe" });
    if (!call.success) throw new Error(call.stderr.toString());
    return call.stdout.toString().trim().split("\n").filter(Boolean);
  }
  const frozen = git("ls-tree", "-r", "--name-only", base, "--", "plays/protocol/expectations.json");
  if (frozen.length > 0) {
    const edits = git("diff", "--no-renames", "--name-only", base, "HEAD");
    const touchesCode = edits.some(
      (p) =>
        /^(apps\/pipe\/src\/|packages\/pipe-plan\/src\/|integrations\/providers\/antigravity\/src\/main\/|app\/src\/main\/)/u.test(
          p,
        ) &&
        !p.endsWith(".test.ts") &&
        !p.split("/").at(-1)?.startsWith("_"),
    );
    if (touchesCode) {
      const evidence = edits.filter(
        (p) =>
          p === "plays/protocol/expectations.json" ||
          /\/agy-(desktop-shapes\.txt|switch\.json)$|^fixtures\/agy-replay\//u.test(p),
      );
      requireThat(
        evidence.length === 0,
        "Land the independent expected outcomes or replay fixtures separately first. Changed " +
          evidence.join(", "),
      );
    }
  }
}

// Compare the reviewed catalog to what this checkout actually sends. Seatd also
// exercises the routes through the running Desktop protocol conformance suite.
const provider = "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity";
const harness = Bun.file(provider + "/DesktopControl.kt");
const recorded = Bun.file("fixtures/desktop-cli-protocol/desktop-requests.json");
if (await harness.exists()) {
  const steer = map.gatewaySteer;
  const routesFile = await Bun.file("app/src/main/kotlin/splice/app/control/DesktopRoutes.kt").text();
  const delivery = map.splice;
  const evidence = new Set(names(delivery.tests));
  for (const [route, row] of Object.entries(delivery.routes)) {
    const [verb, path] = route.split(" ");
    const binding = "route." + verb?.toLowerCase() + '("' + path + '")';
    const guard = routesFile.split(binding)[1]?.match(/^\s*\{\s*guard\.guarded\(call(?:, Door\.([A-Z_]+))?\)/u);
    requireThat(Boolean(guard) && (guard?.[1] ?? "MANAGEMENT") === row.auth, "Wrong guard for " + route);
    requireThat(row.recovery.trim().length > 0, "Missing recovery for " + route);
  }
  type Coverage = { status: string; tests?: string[] };
  const journeys: Record<string, Record<string, Coverage>> = delivery.journeys;
  for (const [phase, cases] of Object.entries(journeys)) {
    for (const [name, row] of Object.entries(cases)) {
      if (row.tests) requireSubset(phase + "." + name, row.tests, evidence);
      if (phase === "P16") requireThat(row.status !== "regression", "A regression cannot qualify " + name);
    }
  }
  const submit = delivery.routes["POST /api/desktop/steer"];
  requireThat(/same ID/u.test(submit.recovery) && /unknown/u.test(submit.recovery), "Lost uncertain ID recovery");
  requireThat(/same ID/u.test(submit.conflicts.ambiguous.action), "Ambiguity cannot authorize a new ID");
  requireThat(/separate send/u.test(submit.conflicts.idConflict.action), "Conflict must preserve the original receipt");
  const native = map.nativeProject;
  requireThat(
    JSON.stringify(native.stopSignature) === '["splice-project-control/v1","stop","space","target","session","id","turn","0","",""]',
    "Changed native Stop signature",
  );
  for (const route of [steer.submit, steer.receipt, native.control, native.helper, native.inbox, native.receipt, native.poll, native.hook]) {
    const [verb, path] = route.split(" ");
    requireThat(routesFile.includes('route.' + verb?.toLowerCase() + '("' + path + '")'), "Lost " + route);
  }
  same("signed priorities", ["next", "now", "withdraw"], names(steer.priority));
  requireThat(
    steer.gatewaySignature.join(",") === "splice-cowork/v2,target,session,id,text,priority",
    "Changed signed field order",
  );
  const code = await harness.text();
  const routes = [...code.matchAll(/^\s*((?:"[a-z_]+"(?:, )?)+) ->/gmu)].flatMap(
    (m) => m[1]?.match(/[a-z_]+/gu) ?? [],
  );
  const handlers = [...controls]
    .filter(([, row]) => row.externalAcpHarness === "handler")
    .map(([name]) => name);
  same("Splice external ACP harness", handlers, [...new Set(routes)]);
  const used = new Set<string>();
  for await (const name of new Bun.Glob("**/*.kt").scan({ cwd: provider })) {
    const text = await Bun.file(provider + "/" + name).text();
    for (const key of text.matchAll(
      /"((?:session|auth|fs|terminal|tool_call|\$)\/[a-z_]+)"|(?:asked|agy\.request)\("(initialize|authenticate)"/gu,
    )) {
      const method = key[1] ?? key[2];
      if (method) used.add(method);
    }
  }
  const clients = Object.entries(map.acp.v1.methods)
    .filter(([, entry]) => entry.gateway)
    .map(([key]) => key);
  same("Splice agy ACP wire", clients, [...used]);
  requireSubset("signed steering", steer.acp, used);
} else if (await recorded.exists()) {
  const { requests, named_by_variable_requests: forwarded } = await recorded.json();
  same("installed control census", [...requests, ...forwarded], [...controls.keys()]);
} else {
  throw new Error("Run this check from a seatd or Splice repository root.");
}

const expected = await Bun.file(import.meta.dir + "/expectations.json").json();
for (const key of expected.requiredActions) {
  const row = controls.get(key);
  requireThat(row?.seatd.kind === "served" && row.outcome === "handled", "Lost an action " + key);
}
requireSubset("minimum set", expected.desktopRequests, new Set(controls.keys()));
requireSubset("minimum frames", expected.desktopFrames, frameKeys);
requireSubset(
  "expected features",
  expected.advertised,
  new Set(names(map.desktopCapabilities).filter((k) => Reflect.get(map.desktopCapabilities, k).length > 0)),
);
requireThat(map.agy.status.SUCCESS === expected.success, "Interrupted success is not a completion");
if (Bun.argv.includes("--delivery-json")) {
  console.log(JSON.stringify(map.splice));
} else {
  // Independent wire checks consume the validated inventory through this command.
  const contract = Bun.spawnSync([process.execPath, "test", "plays/protocol/delivery.test.ts"], {
    stdout: "inherit",
    stderr: "inherit",
  });
  requireThat(contract.success, "Splice delivery contract failed");
  console.log(
    "Protocol inventory verified",
    controls.size,
    "requests,",
    names(map.reverseControls).length,
    "reverse requests,",
    names(map.frames).length,
    "return frames,",
    acp.versions.map((v) => "v" + String(v.version) + " " + String(v.methods.length) + " methods").join(", "),
    "agy",
    agy.version,
  );
}
