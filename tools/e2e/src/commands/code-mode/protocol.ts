import { dumps, isPyObj, obj, type PyValue } from "../../compat/python-json.ts";
import { cpCompare, get, iter, pyEq } from "../../compat/python-values.ts";

export const MAX_REQUESTS = 64;
export const INPUT_BUDGET = 400_000;
export const OUTPUT_BUDGET = 32_000;
export const MAX_BODY = 1_048_576;
/** The one code-mode tool a code_mode_only model sees (V4-388; codex-rs code-mode-protocol PUBLIC_TOOL_NAME). */
export const EXEC_TOOL = "exec";

/** V4-390: a lite tool list as the backend reads it. codex groups every function and custom tool into one
 *  `functions` namespace (create_tools_json_for_responses_lite), so a namespace entry stands for its members. */
export function declaredTools(list: PyValue): PyValue[] {
  return [...iter(list)].flatMap((tool) =>
    isPyObj(tool) && pyEq(get(tool, "type"), "namespace") ? [...iter(get(tool, "tools", []))] : [tool]);
}

/** V4-390: whether [list] declares exec inside the `functions` namespace; the backend then names that
 *  namespace on the call, as codex's history carries it. */
export function execNamespaced(list: PyValue): boolean {
  return [...iter(list)].some((tool) =>
    isPyObj(tool) && pyEq(get(tool, "type"), "namespace") && pyEq(get(tool, "name"), "functions") &&
    [...iter(get(tool, "tools", []))].some((member) => pyEq(get(member, "name"), EXEC_TOOL)));
}

export const int = (n: number | bigint): PyValue => ({ __pyNum: String(n), isFloat: false });
export const isExactInt = (v: PyValue): v is { __pyNum: string; isFloat: false } =>
  typeof v === "object" && v !== null && "__pyNum" in v && !(v as { isFloat: boolean }).isFloat;

/** A synthetic client tool's declaration: every property required, none beside them. */
export function toolDefinition(name: string, description: string, properties: [string, PyValue][]): PyValue {
  return obj([["name", name], ["description", description], ["input_schema", obj([
    ["type", "object"], ["properties", obj(properties)], ["required", properties.map(([k]) => k)],
    ["additionalProperties", false],
  ])]]);
}

/** The value with every object's keys in code-point order, as json.dumps(sort_keys=True) writes them. */
export function sortKeys(v: PyValue): PyValue {
  if (Array.isArray(v)) return v.map(sortKeys);
  if (isPyObj(v)) return obj([...v.__pyObj].sort(([a], [b]) => cpCompare(a, b)).map(([k, y]) => [k, sortKeys(y)]));
  return v;
}
/** json.dumps(v, sort_keys=True) with the default separators: the call signatures and the fixture and catalog hashes. */
export const sortKeysDump = (v: PyValue): string => dumps(sortKeys(v));
