import { expect, test } from "bun:test";
import type { CurrentInventory, SourceUnit } from "./current-inventory";
import { contextReason, dispositionFindings, type Dispositions } from "./current-coverage";
import { ScopeReach } from "./current-reached-through";
import { readCurrentRecord } from "./current-records";

const unit = (id: string, incoming: string[], state: "required" | "foreign-context" = "required"): SourceUnit => ({
  id, file: "codex-rs/core/src/lib.rs", kind: "function_item", label: id, line: 1, start: 0, end: 1, sha256: `${id}-source`, ownership: "ported",
  foreignScope: { state, algorithm: "ast-import-member-closure-v1", selectorsSha256: "a".repeat(64), incoming: incoming.map(from => ({ from, relation: "call" })), route: [] },
});
const reach = (...units: SourceUnit[]) => new ScopeReach({ units } as CurrentInventory);
const named = (...ids: string[]) => ids.map(id => ({ id, sha256: `${id}-source` }));

test("a unit counts as behind an entry function only when every route to it passes through that function", () => {
  const scope = reach(unit("dispatch", ["lib.rs"]), unit("review", ["dispatch"]), unit("decide", ["review"]), unit("deadline", ["decide", "deadline"]), unit("format", ["decide", "dispatch"]));
  expect(["review", "decide", "deadline"].map(id => scope.onlyThrough(id, named("review")))).toEqual([true, true, true]);
  expect(["dispatch", "format", "unknown"].map(id => scope.onlyThrough(id, named("review")))).toEqual([false, false, false]);
});

test("a unit shared by two features counts only when the record names both", () => {
  const scope = reach(unit("dispatch", ["lib.rs"]), unit("review", ["dispatch"]), unit("history", ["dispatch"]), unit("event", ["review", "history"]), unit("field", ["event"]));
  expect(["review", "history"].map(id => scope.onlyThrough("field", named(id)))).toEqual([false, false]);
  expect(["review", "history", "event", "field"].map(id => scope.onlyThrough(id, named("review", "history")))).toEqual([true, true, true, true]);
  expect(scope.onlyThrough("dispatch", named("review", "history"))).toBe(false);
  expect(scope.onlyThrough("field", [...named("review"), { id: "history", sha256: "other-source" }])).toBe(false);
  expect(scope.onlyThrough("field", [])).toBe(false);
});

test("a reference from outside the closure is another route", () => {
  const scope = reach(unit("dispatch", ["lib.rs"]), unit("review", ["dispatch"]), unit("telemetry", [], "foreign-context"), unit("decide", ["review", "telemetry"]));
  expect(scope.onlyThrough("decide", named("review"))).toBe(false);
});

test("a changed or excluded entry function supports no exclusion", () => {
  const units = [unit("dispatch", ["lib.rs"]), unit("review", ["dispatch"]), unit("decide", ["review"])];
  expect(reach(...units).onlyThrough("decide", [{ id: "review", sha256: "other-source" }])).toBe(false);
  units[1] = unit("review", [], "foreign-context");
  expect(reach(...units).onlyThrough("decide", named("review"))).toBe(false);
});

test("approval-review exclusions end when other CodeMode code reaches the same unit", () => {
  const inventory: CurrentInventory = readCurrentRecord("inventory"), dispositions: Dispositions = readCurrentRecord("dispositions");
  const find = (file: string, label: string) => inventory.units.find(item => item.file === file && item.kind === "function_item" && item.label === label)!;
  const decide = find("codex-rs/core/src/guardian/decision.rs", "decide_approval");
  const submit = find("codex-rs/core/src/tools/code_mode/mod.rs", "submit_nested_tool");
  // One record keeps this quick; the other units then only read as missing.
  const reviewed = { ...dispositions, units: dispositions.units.filter(item => item.id === decide.id) };
  expect(contextReason(decide, inventory)).toContain("automatic approval review");
  const refused = `in-scope behavior cannot be removed as implementation context: ${decide.id}`;
  expect(dispositionFindings(inventory, reviewed)).not.toContain(refused);
  decide.foreignScope!.incoming.push({ from: submit.id, relation: "call" });
  expect(contextReason(decide, inventory)).toBeUndefined();
  expect(dispositionFindings(inventory, reviewed)).toContain(refused);
});
