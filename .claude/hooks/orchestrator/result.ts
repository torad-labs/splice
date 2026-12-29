/** Hook module result type — drives the runner state machine.
 *
 *  The runner checks what a module returns with `isHookResult` and ignores anything that does not have this shape.
 */
export type ResultKind = "block" | "inject" | "warn" | "pass";

export interface HookResult {
  kind: ResultKind;
  payload: string;
  moduleName: string;
}

const KINDS: ReadonlySet<string> = new Set(["block", "inject", "warn", "pass"]);

export function hookResult(kind: ResultKind, payload: string, moduleName: string): HookResult {
  return { kind, payload, moduleName };
}

/** Structural, because an interface compiles away: this verifies the shape the runner depends on and rejects
 *  anything else. */
export function isHookResult(value: unknown): value is HookResult {
  if (value === null || typeof value !== "object") return false;
  const candidate = value as Record<string, unknown>;
  return (
    typeof candidate.kind === "string" &&
    KINDS.has(candidate.kind) &&
    typeof candidate.payload === "string" &&
    typeof candidate.moduleName === "string"
  );
}
