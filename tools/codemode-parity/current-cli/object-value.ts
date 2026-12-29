import assert from "node:assert/strict";
import type { ObjectValue } from "./types";

export function objectValue(value: unknown, label: string): ObjectValue {
  assert.ok(value !== null && typeof value === "object" && !Array.isArray(value), `${label} must be an object`);
  return value as ObjectValue;
}
