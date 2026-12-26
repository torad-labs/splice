// The generated current-reference records are committed compressed: their JSON is about 13 times larger.
// Every hash a receipt or a finding names is of the decoded bytes, so the archive's own encoding is never evidence.
import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { gunzipSync, gzipSync } from "node:zlib";

export type CurrentRecord = "inventory" | "dispositions" | "context";

export const currentRecordPath = (record: CurrentRecord): string => resolve(import.meta.dir, `current-${record}.json.gz`);

export const currentRecordBytes = (record: CurrentRecord): Buffer => gunzipSync(readFileSync(currentRecordPath(record)));

export const readCurrentRecord = <T>(record: CurrentRecord): T => JSON.parse(currentRecordBytes(record).toString());

/** A destination without the .gz suffix is written as plain JSON, to read or compare by hand. */
export function writeCurrentRecord(destination: string, value: unknown): void {
  const text = JSON.stringify(value, null, 2) + "\n";
  writeFileSync(destination, destination.endsWith(".gz") ? gzipSync(text, { level: 9 }) : text);
}
