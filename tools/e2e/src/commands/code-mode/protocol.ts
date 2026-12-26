import { isPyObj, type PyValue } from "../../compat/python-json.ts";
import { get, iter, pyEq } from "../../compat/python-values.ts";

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
