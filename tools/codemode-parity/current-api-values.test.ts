import { afterAll, beforeAll, expect, test } from "bun:test";
import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, resolve } from "node:path";
import { apiMemberValues } from "./current-api-values";
import { artifact, sha256 } from "./qualification";
import type { CurrentInventory, SourceUnit } from "./current-inventory";
import type { ApiJob } from "./current-core-api-witness";

const modelPath = "codex-rs/protocol/src/models.rs", definitionPath = "codex-rs/code-mode-protocol/src/definition.rs";
const image = "InputImage {\n        #[serde(flatten)]\n        image: ImageReference,\n        detail: Option<String>,\n    }";
const text = "InputText { text: String }";
const content = `pub enum FunctionCallOutputContentItem {\n    ${image},\n    ${text},\n}`;
const inline = "Inline { image_url: String }", file = "File { file_id: String }";
const imageReference = `pub enum ImageReference {\n    ${inline},\n    ${file},\n}`;
const callResult = "pub struct CallResult {\n    is_error: Option<bool>,\n    #[serde(rename = \"_meta\")]\n    meta: Option<Value>,\n}";
const clip = "pub struct Clip { pub seconds: u32 }", mediaPath = "codex-rs/protocol/src/models/media.rs";
const mixed = "pub struct Mixed { pub owned: other_crate::ImageReference, pub clip: Clip }";
const models = `use media::Clip;\n#[serde(tag = "type", rename_all = "snake_case")]\n${content}\n\n#[serde(untagged)]\n${imageReference}\n\n#[serde(rename_all = "camelCase")]\n${callResult}\n\n${mixed}\n`;
const definition = "pub struct ToolDefinition {\n    pub name: String,\n    pub description: String,\n}";
const toolSpecPath = "codex-rs/tools/src/tool_spec.rs", responsePath = "codex-rs/tools/src/responses_api.rs";
const toolSpec = 'use crate::responses_api::ResponsesApiTool;\n#[serde(tag = "type", rename_all = "snake_case")]\npub enum ToolSpec { Function(ResponsesApiTool) }';
const response = "pub struct ResponsesApiTool { pub name: String, pub strict: bool }";
const descriptionPath = "codex-rs/code-mode-protocol/src/description.rs";
const waitLiteral = 'const WAIT_DESCRIPTION_TEMPLATE: &str = r#"Wait fixture."#;';
const waitFactory = "fn create_wait_tool(description: Option<&str>) -> ToolSpec { codex_code_mode::build_wait_tool_description().trim(); unimplemented!() }";
const driver = `fn evaluate() { match "response_content_item" { "response_content_item" => roundtrip::<codex_protocol::models::FunctionCallOutputContentItem>(value), "call_result" => roundtrip::<codex_protocol::models::CallResult>(value), "mixed" => roundtrip::<codex_protocol::models::Mixed>(value), _ => () }; prepare_code_mode_tool_definitions(None); json!({"prepared_by_spec":prepared_by_spec}); json!({"declaration":tools::wait_spec::create_wait_tool(None)}); from_value::<codex_protocol::mcp::CallToolResult>(result); from_value::<codex_protocol::models::ResponseInputItem>(v["item"].clone()); }`;
let directory: string, inventory: CurrentInventory, build: { sourceRepository: string; driverSources: Awaited<ReturnType<typeof artifact>>[] };

function unit(path: string, source: string, kind: string, label: string, declaration: string): SourceUnit {
  const start = Buffer.byteLength(source.slice(0, source.indexOf(declaration)));
  if (!source.includes(declaration)) throw new Error(`test declaration absent: ${label}`);
  return { id: `${path}#${kind}@${start}`, file: path, kind, label, line: source.slice(0, source.indexOf(declaration)).split("\n").length,
    start, end: start + Buffer.byteLength(declaration), sha256: sha256(declaration), ownership: "ported" };
}
function git(...args: string[]): string {
  const result = Bun.spawnSync(["git", "-C", directory, ...args], { stdout: "pipe", stderr: "pipe" });
  if (result.exitCode !== 0) throw new Error(result.stderr.toString());
  return result.stdout.toString().trim();
}
beforeAll(async () => {
  directory = await mkdtemp(resolve(tmpdir(), "splice-api-values-"));
  for (const [path, source] of [[modelPath, models], [mediaPath, clip], [definitionPath, definition], [toolSpecPath, toolSpec], [responsePath, response], [descriptionPath, waitLiteral], ["src/main.rs", driver], ["src/wait_spec.rs", waitFactory]]) {
    await mkdir(dirname(resolve(directory, path!)), { recursive: true }); await writeFile(resolve(directory, path!), source!);
  }
  git("init", "--quiet"); git("add", "."); git("-c", "user.name=Source fixture", "-c", "user.email=fixture@localhost", "commit", "--quiet", "-m", "immutable value fixture");
  const units = [
    unit(modelPath, models, "enum_item", "FunctionCallOutputContentItem", content),
    unit(modelPath, models, "enum_variant", "InputImage", image), unit(modelPath, models, "enum_variant", "InputText", text),
    unit(modelPath, models, "field_declaration", "image", "image: ImageReference"), unit(modelPath, models, "field_declaration", "detail", "detail: Option<String>"),
    unit(modelPath, models, "field_declaration", "text", "text: String"),
    unit(modelPath, models, "enum_item", "ImageReference", imageReference),
    unit(modelPath, models, "enum_variant", "Inline", inline), unit(modelPath, models, "enum_variant", "File", file),
    unit(modelPath, models, "field_declaration", "image_url", "image_url: String"), unit(modelPath, models, "field_declaration", "file_id", "file_id: String"),
    unit(modelPath, models, "struct_item", "CallResult", callResult),
    unit(modelPath, models, "field_declaration", "is_error", "is_error: Option<bool>"), unit(modelPath, models, "field_declaration", "meta", "meta: Option<Value>"),
    unit(modelPath, models, "struct_item", "Mixed", mixed),
    unit(modelPath, models, "field_declaration", "owned", "pub owned: other_crate::ImageReference"), unit(modelPath, models, "field_declaration", "clip", "pub clip: Clip"),
    unit(mediaPath, clip, "struct_item", "Clip", clip), unit(mediaPath, clip, "field_declaration", "seconds", "pub seconds: u32"),
    unit(definitionPath, definition, "struct_item", "ToolDefinition", definition),
    unit(definitionPath, definition, "field_declaration", "name", "pub name: String"), unit(definitionPath, definition, "field_declaration", "description", "pub description: String"),
    unit(toolSpecPath, toolSpec, "enum_item", "ToolSpec", "pub enum ToolSpec { Function(ResponsesApiTool) }"),
    unit(toolSpecPath, toolSpec, "enum_variant", "Function", "Function(ResponsesApiTool)"),
    unit(toolSpecPath, toolSpec, "ordered_field_declaration_list", "(ResponsesApiTool)", "(ResponsesApiTool)"),
    unit(responsePath, response, "struct_item", "ResponsesApiTool", response),
    unit(responsePath, response, "field_declaration", "name", "pub name: String"), unit(responsePath, response, "field_declaration", "strict", "pub strict: bool"),
    unit(descriptionPath, waitLiteral, "const_item", "WAIT_DESCRIPTION_TEMPLATE", waitLiteral),
  ];
  inventory = { schema: 2, generator: "fixture", sourceRevision: git("rev-parse", "HEAD"), sourceTree: git("rev-parse", "HEAD^{tree}"),
    sourceCargoLockSha256: "", astGrepVersion: "", discoveredCrates: [], grpcMethods: [], globalHelpers: [], denominatorSha256: "", units,
    files: [[modelPath, models], [mediaPath, clip], [definitionPath, definition], [toolSpecPath, toolSpec], [responsePath, response], [descriptionPath, waitLiteral]].map(([path, source]) => ({ path: path!, sha256: sha256(source!), gitBlob: "", discovery: "module", units: units.filter(unit => unit.file === path).length })) };
  build = { sourceRepository: directory, driverSources: [await artifact(resolve(directory, "src/main.rs")), await artifact(resolve(directory, "src/wait_spec.rs"))] };
});
afterAll(async () => { await rm(directory, { recursive: true, force: true }); });

function job(referencePath: Array<string | number> = ["value"]): ApiJob {
  return { id: "image", reference_input: { operation: "protocol_shape", type: "response_content_item" }, candidate_input: { operation: "format" }, reference_path: referencePath, candidate_path: ["content", 0] };
}
/** The sorted names of the declarations one compared value credits. */
async function labels(plan: ApiJob, value: unknown): Promise<string[]> {
  return (await apiMemberValues([{ ...plan, candidate_path: ["value"] }], [{ result: { value } }], [{ result: { value } }], inventory, build)).map(found => inventory.units.find(unit => unit.id === found.id)!.label).sort();
}
const item = { type: "input_image", image_url: "https://image.invalid/a", detail: "original" };

test("flattened image reference fields bind only the uniquely serialized untagged variant", async () => {
  const values = await apiMemberValues([job()], [{ result: { value: item } }], [{ result: { content: [item] } }], inventory, build);
  const ids = new Set(values.map(value => value.id));
  for (const label of ["ImageReference", "Inline", "image", "image_url"]) expect(ids.has(inventory.units.find(unit => unit.label === label)!.id)).toBe(true);
  expect(ids.has(inventory.units.find(unit => unit.label === "File")!.id)).toBe(false);
  expect(ids.has(inventory.units.find(unit => unit.label === "file_id")!.id)).toBe(false);
  expect(await labels(job(), { type: "input_image", detail: "original" })).toEqual(["FunctionCallOutputContentItem", "InputImage", "detail"]);
  // A field's type is the one its own path or import names, never a namesake in another crate.
  const mixedPlan: ApiJob = { ...job(), reference_input: { operation: "protocol_shape", type: "mixed" } };
  expect(await labels(mixedPlan, { owned: { image_url: "https://image.invalid/a" }, clip: { seconds: 1 } })).toEqual(["Clip", "Mixed", "clip", "owned", "seconds"]);
  // A script's uploaded file is credited only for the line its own item wrote.
  const output = [{ type: "input_text", text: "file-X" }, { type: "input_image", file_id: "file-X" }];
  const plan: ApiJob = { id: "script", reference_input: { operation: "script_value", item: { output } }, candidate_input: { operation: "tool_output" }, reference_path: ["value"], candidate_path: ["value"] };
  expect(await labels(plan, "file-X\nfile-X")).toEqual(["File", "file_id"]);
  expect(await labels(plan, "file-X")).toEqual([]);
});

test("a struct's rename_all names its fields on the wire, except one with a name of its own", async () => {
  const plan: ApiJob = { ...job(), reference_input: { operation: "protocol_shape", type: "call_result" }, candidate_path: ["value"] };
  const seen = async (value: object) => (await apiMemberValues([plan], [{ result: { value } }], [{ result: { value } }], inventory, build)).map(found => inventory.units.find(unit => unit.id === found.id)!.label);
  expect(await seen({ isError: true, _meta: {} })).toEqual(["is_error", "meta", "CallResult"]);
  expect(await seen({ is_error: true, meta: {} })).toEqual(["CallResult"]);
});

test("prepared ToolDefinition values come only from their compared collector output", async () => {
  const plan: ApiJob = { id: "prepared", reference_input: { operation: "tool_spec_shape" }, candidate_input: { operation: "collect" }, reference_path: ["prepared_by_spec", 0], candidate_path: ["prepared"] };
  const value = { name: "alpha", description: "Alpha" };
  const values = await apiMemberValues([plan], [{ result: { prepared_by_spec: [[value]], api: [{ strict: true }] } }], [{ result: { prepared: [value] } }], inventory, build);
  expect(values).toHaveLength(3);
  expect(values.every(value => value.id.startsWith(definitionPath))).toBe(true);
  expect(values.every(value => value.path[0] === "prepared" && value.path[1] === "prepared_by_spec")).toBe(true);
});

test("unchanged driver identity cannot bless changed immutable source hashes", async () => {
  const changed = structuredClone(inventory); changed.files[0]!.sha256 = "0".repeat(64);
  await expect(apiMemberValues([job()], [{ result: { value: item } }], [{ result: { content: [item] } }], changed, build)).rejects.toThrow();
});

test("a compared wait declaration binds the actual ToolSpec variant and its typed Responses API fields", async () => {
  const plan: ApiJob = { id: "wait", reference_input: { operation: "catalog_wait" }, candidate_input: { operation: "catalog_wait" }, reference_path: ["declaration"], candidate_path: ["declaration"] };
  const value = { type: "function", name: "wait", strict: false };
  const values = await apiMemberValues([plan], [{ result: { declaration: value } }], [{ result: { declaration: value } }], inventory, build);
  expect(values).toHaveLength(6);
  expect(values.some(value => value.id === inventory.units.find(unit => unit.label === "Function")!.id)).toBe(true);
  const whole = await apiMemberValues([{ ...plan, reference_path: [], candidate_path: [] }], [{ result: { declaration: value } }], [{ result: { declaration: value } }], inventory, build);
  expect(whole).toEqual(values);
  const member = await apiMemberValues([{ ...plan, reference_path: ["declaration", "name"], candidate_path: ["name"] }], [{ result: { declaration: value } }], [{ result: { name: "wait" } }], inventory, build);
  expect(member.map(value => value.id)).toEqual([inventory.units.find(unit => unit.file === responsePath && unit.label === "name")!.id]);
  await expect(apiMemberValues([plan], [{ result: { declaration: value } }], [{ result: { declaration: { ...value, strict: true } } }], inventory, build)).rejects.toThrow();
});

test("the wait template requires its actual default-rendered fragment and cannot inherit a catalog override", async () => {
  const plan: ApiJob = { id: "wait-template", reference_input: { operation: "catalog_wait" }, candidate_input: { operation: "catalog_wait" }, reference_path: [], candidate_path: [] };
  const declaration = { type: "function", name: "wait", strict: false, description: "Prefix\nWait fixture." };
  const constant = inventory.units.find(unit => unit.label === "WAIT_DESCRIPTION_TEMPLATE")!;
  const observe = (job: ApiJob, description: string) => apiMemberValues([job], [{ result: { declaration: { ...declaration, description } } }], [{ result: { declaration: { ...declaration, description } } }], inventory, build);
  const found = (await observe(plan, declaration.description)).find(value => value.id === constant.id);
  expect(found?.relation).toBe("rendered-source-value-v1"); expect(found?.fragmentSha256).toBe(sha256("Wait fixture."));
  expect((await observe(plan, "Different template")).some(value => value.id === constant.id)).toBe(false);
  const overridden = { ...plan, reference_input: { ...plan.reference_input, model_messages: { tools: { code_mode: { wait: { description: declaration.description } } } } } };
  expect((await observe(overridden, declaration.description)).some(value => value.id === constant.id)).toBe(false);
});
