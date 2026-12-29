import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { parseLosslessJson } from "./current-witness";

/** Every keyword the reference's schema type reads, each with every kind of value, right and wrong, as JSON text. */
const keywords = ["$ref", "type", "description", "encrypted", "enum", "items", "minItems", "properties", "required", "additionalProperties", "anyOf", "oneOf", "allOf", "$defs", "definitions"];
const values = ["null", "true", "false", '""', "0", "-1", "1.5", '"string"', '"object"', '"unknown"', "[]", "{}", '["string","null"]', '["string","bogus"]', '["x",3]',
  '{"type":"object"}', '{"x":{"type":"string"}}', "[{}]", '[{"type":"string"}]', '{"$ref":"#/$defs/x"}'];

/** The schema projection's cases: roots of every JSON type, the keywords above, then the special cases. */
export function schemaFixtures(): Array<Record<string, any>> {
  const rows: Array<Record<string, any>> = readFileSync(resolve(import.meta.dir, "current-schema-fixtures.jsonl"), "utf8").trimEnd().split("\n").map(line => { const { id: _id, ...body } = parseLosslessJson(line); return body; });
  const special = rows.findIndex(row => row.schema && !Array.isArray(row.schema) && Object.keys(row.schema).length > 0);
  return rows.toSpliced(special, 0, ...keywords.flatMap(keyword => values.map(value => parseLosslessJson(`{"operation":"schema_projection","schema":{${JSON.stringify(keyword)}:${value}}}`))));
}
