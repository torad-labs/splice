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
const entry = { id: "review", sha256: "review-source" };

test("a unit counts as behind an entry function only when every route to it passes through that function", () => {
  const scope = reach(unit("dispatch", ["lib.rs"]), unit("review", ["dispatch"]), unit("decide", ["review"]), unit("deadline", ["decide", "deadline"]), unit("format", ["decide", "dispatch"]));
  expect(["review", "decide", "deadline"].map(id => scope.onlyThrough(id, entry))).toEqual([true, true, true]);
  expect(["dispatch", "format", "unknown"].map(id => scope.onlyThrough(id, entry))).toEqual([false, false, false]);
});

test("a reference from outside the closure is another route", () => {
  const scope = reach(unit("dispatch", ["lib.rs"]), unit("review", ["dispatch"]), unit("telemetry", [], "foreign-context"), unit("decide", ["review", "telemetry"]));
  expect(scope.onlyThrough("decide", entry)).toBe(false);
});

test("a changed or excluded entry function supports no exclusion", () => {
  const units = [unit("dispatch", ["lib.rs"]), unit("review", ["dispatch"]), unit("decide", ["review"])];
  expect(reach(...units).onlyThrough("decide", { ...entry, sha256: "other-source" })).toBe(false);
  units[1] = unit("review", [], "foreign-context");
  expect(reach(...units).onlyThrough("decide", entry)).toBe(false);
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
