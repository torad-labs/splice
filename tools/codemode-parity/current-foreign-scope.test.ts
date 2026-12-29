import { expect, test } from "bun:test";
import { auditScope } from "./_scope-fixture";

async function scope(sources: Record<string, string>, reverse = false) {
  const result = await auditScope(sources, [
    { path: "codex-rs/code-mode/Cargo.toml", source: '[package]\nname="codex-code-mode"\n[dependencies]\nserde_json="1"\n' },
    { path: "codex-rs/protocol/Cargo.toml", source: '[package]\nname="codex-protocol"\n[dependencies]\nserde="1"\n' },
  ], reverse);
  return { ...result, selected: (file: string, header: string) => result.functions(file, text => text.slice(0, text.indexOf("{")).includes(header)) };
}

test("associated helpers remain required through crate-root reexports and aliases", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::ToolName as Name; pub fn exec() { Name::new(); }",
    "codex-rs/protocol/src/lib.rs": "mod tool_name; pub use tool_name::ToolName;",
    "codex-rs/protocol/src/tool_name.rs": "pub struct ToolName; impl ToolName { pub fn new() {} pub fn unused() {} }",
  });
  expect(result.selected("codex-rs/protocol/src/tool_name.rs", "fn new")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/tool_name.rs", "fn unused")).toEqual(["foreign-context"]);
  expect(result.unresolved).toEqual([]);
  // `{self}` binds the module under its own name, `{self as set}` under the given one.
  const grouped = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::tools::{self, Other}; use codex_protocol::kit::{self as set}; pub fn exec(_: Other) { tools::Name::new(); set::open(); }",
    "codex-rs/protocol/src/lib.rs": "pub mod tools { pub struct Other; pub struct Name; impl Name { pub fn new() {} pub fn unused() {} } } pub mod kit { pub fn open() {} }",
  });
  for (const [name, state] of [["fn new", "required"], ["fn open", "required"], ["fn unused", "foreign-context"]] as const) expect(grouped.selected("codex-rs/protocol/src/lib.rs", name)).toEqual([state]);
  expect(grouped.unresolved).toEqual([]);
});

test("serializing an inferred local DTO retains its complete wire fields and exact local serde helper", async () => {
  const file="codex-rs/protocol/src/lib.rs",source=`use serde::Serialize;
pub fn active() {
    #[derive(Default, Serialize)]
    struct WireReply {
        #[serde(serialize_with = "write_chunk")]
        chunk_id: Option<String>,
        exit_code: Option<i32>,
        state: WireState,
    }
    #[derive(Default, Serialize)]
    enum WireState { #[default] Ready, Other }
    fn write_chunk<S: serde::Serializer>(value: &Option<String>, serializer: S) -> Result<S::Ok, S::Error> { value.serialize(serializer) }
    let result = WireReply { state: WireState::Ready, ..Default::default() };
    let _ = serde_json::to_value(result);
}
pub struct OtherReply { chunk_id: bool, exit_code: bool }
`;
  const result=await scope({"codex-rs/code-mode/src/lib.rs":"pub fn exec() { codex_protocol::active(); }",[file]:source});
  const state=(kind:string,text:string)=>result.selections.get(`${file}#${kind}@${Buffer.byteLength(source.slice(0,source.indexOf(text)))}`)?.state;
  for(const field of["chunk_id: Option<String>","exit_code: Option<i32>","state: WireState"])expect(state("field_declaration",field)).toBe("required");
  expect(state("enum_variant","Other }")).toBe("required");
  expect(result.selected(file,"fn write_chunk")).toEqual(["required"]);
  for(const field of["chunk_id: bool","exit_code: bool"])expect(state("field_declaration",field)).toBe("foreign-context");
});

test("tuple enum variants retain their own name when their payload contains a static lifetime", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::ToolEnvironments; pub fn exec() { ToolEnvironments::single(); }",
    "codex-rs/protocol/src/lib.rs": "pub enum ToolEnvironments { Arguments(Vec<(&'static str, String)>), All } impl ToolEnvironments { pub fn single() -> Self { Self::Arguments(vec![]) } }",
  });
  expect(result.unresolved).toEqual([]);
  const variant = [...result.selections].find(([id]) => id.includes("#enum_variant@"));
  expect(variant?.[1].state).toBe("required");
});

test("inline module reexports bind the exact helper without importing a same-named sibling", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::outer::Payload; pub fn exec() { Payload::make(); }",
    "codex-rs/protocol/src/lib.rs": "pub mod outer { pub use self::inner::Payload; mod inner { pub struct Payload; impl Payload { pub fn make() { helper(); } } fn helper() {} } } mod unrelated { pub struct Payload; impl Payload { pub fn make() {} } }",
  });
  expect(result.unresolved).toEqual([]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn make")).toEqual(["required", "foreign-context"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn helper")).toEqual(["required"]);
});

test("an imported source macro remains a required dependency", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::report_error; pub fn exec() { report_error!(\"failure\"); }",
    "codex-rs/protocol/src/lib.rs": "macro_rules! report_error { ($message:expr) => { panic!(\"{}\", $message) }; } pub(crate) use report_error;",
  });
  expect(result.unresolved).toEqual([]);
  expect([...result.selections].filter(([id]) => id.includes("#macro_definition@")).map(([,selection])=>selection.state)).toEqual(["required"]);
});

test("a called local helper shadows the global helper while an uncalled local body stays outside the closure", async () => {
  const result=await scope({
    "codex-rs/code-mode/src/lib.rs":"pub fn exec() { codex_protocol::active(); }",
    "codex-rs/protocol/src/lib.rs":"pub fn active() { fn needed() { leaf(); } fn unused() { unrelated(); } needed(); } fn needed() {} fn leaf() {} fn unrelated() {}",
  });
  expect(result.unresolved).toEqual([]);
  expect(result.selected("codex-rs/protocol/src/lib.rs","fn needed")).toEqual(["required","foreign-context"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs","fn leaf")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs","fn unused")).toEqual(["foreign-context"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs","fn unrelated")).toEqual(["foreign-context"]);
  // An import in a function body belongs to that body: the sibling's `f` is another function.
  const imports=await scope({
    "codex-rs/code-mode/src/lib.rs":"pub fn exec() { codex_protocol::first(); }",
    "codex-rs/protocol/src/lib.rs":"pub fn first() { use crate::a::run as f; use crate::c::*; f(); pick(); } pub fn second() { use crate::b::run as f; f(); } pub mod a { pub fn run() {} } pub mod b { pub fn run() {} } pub mod c { pub fn pick() {} pub fn idle() {} }",
  });
  expect(imports.unresolved).toEqual([]);
  expect(imports.selected("codex-rs/protocol/src/lib.rs","fn run")).toEqual(["required","foreign-context"]);
  expect(imports.selected("codex-rs/protocol/src/lib.rs","fn pick")).toEqual(["required"]);
  expect(imports.selected("codex-rs/protocol/src/lib.rs","fn idle")).toEqual(["foreign-context"]);
});

test("reexport cycle resolution is independent of declaration and file order", async () => {
  const sources = {
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::{CellId, RuntimeResponse}; pub fn exec(id: CellId) { let _ = RuntimeResponse::new(id); }",
    "codex-rs/protocol/src/lib.rs": "mod session; mod response; pub use session::CellId; pub use response::RuntimeResponse;",
    "codex-rs/protocol/src/session.rs": "use crate::RuntimeResponse; pub struct CellId; impl CellId { pub fn new() -> Self { Self } pub fn reply(&self) -> RuntimeResponse { RuntimeResponse::new(Self::new()) } }",
    "codex-rs/protocol/src/response.rs": "use crate::CellId; pub struct RuntimeResponse { id: CellId } impl RuntimeResponse { pub fn new(id: CellId) -> Self { Self { id } } }",
  };
  const forward = await scope(sources), backward = await scope(Object.fromEntries(Object.entries(sources).reverse()), true);
  expect([...backward.selections]).toEqual([...forward.selections]);
  expect(backward.unresolved).toEqual(forward.unresolved);
  expect(forward.unresolved).toEqual([]);
});

test("type aliases retain associated project helpers", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Alias; pub fn exec() { Alias::new(); }",
    "codex-rs/protocol/src/lib.rs": "pub struct ToolName; pub type Alias = ToolName; impl ToolName { pub fn new() {} }",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn new")).toEqual(["required"]);
  expect(result.unresolved).toEqual([]);
});

test("glob reexports retain associated methods without selecting unrelated methods", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::*; pub fn exec() { ToolName::new(); }",
    "codex-rs/protocol/src/lib.rs": "mod tool_name; pub use tool_name::*;",
    "codex-rs/protocol/src/tool_name.rs": "pub struct ToolName; impl ToolName { pub fn new() {} pub fn unused() {} }",
  });
  expect(result.selected("codex-rs/protocol/src/tool_name.rs", "fn new")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/tool_name.rs", "fn unused")).toEqual(["foreign-context"]);
});

test("unresolved project imports produce blocking diagnostics", async () => {
  for (const caller of ["use codex_protocol::missing::ToolName; pub fn exec() { ToolName::new(); }", "pub fn exec() { use codex_protocol::missing::ToolName; ToolName::new(); }"]) {
    const result = await scope({ "codex-rs/code-mode/src/lib.rs": caller, "codex-rs/protocol/src/tool_name.rs": "pub struct ToolName; impl ToolName { pub fn new() {} }" });
    expect(result.unresolved.some(issue => issue.expression === "ToolName::new" && issue.paths.includes("codex_protocol::missing::ToolName::new"))).toBe(true);
  }
});

test("a derived deserialize call requires the type that derives it, and one without the derive stays unresolved", async () => {
  const sources = (derive: string, before = "") => ({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::models::Body; pub fn exec<'de, D: serde::Deserializer<'de>>(input: D) { let _ = Body::deserialize(input); }",
    "codex-rs/protocol/src/models.rs": `${before}#[derive(Debug${derive})]\n#[serde(untagged)]\npub enum Body { Text(String) }`,
  });
  const derived = await scope(sources(", Deserialize"));
  expect(derived.unresolved).toEqual([]);
  expect([...derived.selections].some(([id, value]) => id.startsWith("codex-rs/protocol/src/models.rs#enum_item@") && value.state === "required")).toBe(true);
  // The derive of the type written directly above is not Body's.
  for (const before of ["", "#[derive(Deserialize)]\npub struct Above;\n"]) expect((await scope(sources("", before))).unresolved.some(issue => issue.expression === "Body::deserialize")).toBe(true);
});

test("external imports and prelude types are not unresolved project references", async () => {
  const result = await scope({ "codex-rs/code-mode/src/lib.rs": "use std::sync::Arc; use serde_json::Value; pub fn exec(input: Value) { let _ = Arc::new(input); }" });
  expect(result.unresolved).toEqual([]);
});

test("receiver dispatch follows inherited trait methods", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Runtime; pub fn exec(runtime: &dyn Runtime) { runtime.handle(); }",
    "codex-rs/protocol/src/lib.rs": "pub trait Executor { fn handle(&self) {} fn unrelated(&self) {} } pub trait Runtime: Executor {}",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn handle")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn unrelated")).toEqual(["foreign-context"]);
  // Formatting dispatches to an implementation in whichever file holds it.
  const formatted = await scope({
    "codex-rs/code-mode/src/lib.rs": 'use codex_protocol::model::Item; pub fn exec(item: Item) { let _ = format!("{}", item); }',
    "codex-rs/protocol/src/lib.rs": "pub mod model; mod display;", "codex-rs/protocol/src/model.rs": "pub struct Item;",
    "codex-rs/protocol/src/display.rs": "use crate::model::Item; impl std::fmt::Display for Item { fn fmt(&self) {} } impl Item { fn idle(&self) {} }",
  });
  expect(formatted.selected("codex-rs/protocol/src/display.rs", "fn fmt")).toEqual(["required"]);
  expect(formatted.selected("codex-rs/protocol/src/display.rs", "fn idle")).toEqual(["foreign-context"]);
});
test("typed serde fields retain named visitor/default helpers without selecting unrelated functions", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Payload; pub fn exec(input: Payload) { let _ = serde_json::to_value(input); }",
    "codex-rs/protocol/src/lib.rs": 'pub struct Payload { #[serde(default = "default_mode", deserialize_with = "deserialize_mode")] pub mode: String } fn default_mode() -> String { String::new() } fn deserialize_mode() {} fn unrelated() {}',
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn default_mode")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn deserialize_mode")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn unrelated")).toEqual(["foreign-context"]);
  // A field typed by an alias carries the fields of the type behind it.
  const aliased = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Outer; pub fn exec(input: Outer) { let _ = serde_json::to_value(input); }",
    "codex-rs/protocol/src/lib.rs": "pub struct Outer { pub inner: Alias } pub type Alias = Vec<Inner>; pub struct Inner { pub deep: bool } pub struct Idle { pub deep: bool }",
  });
  expect([...aliased.selections].filter(([id]) => id.includes("#field_declaration@")).map(([, value]) => value.state)).toEqual(["required", "required", "foreign-context"]);
});
test("const function names remain callable dependency members", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Policy; pub fn exec() { Policy::new(); }",
    "codex-rs/protocol/src/lib.rs": "pub struct Policy; impl Policy { pub const fn new() -> Self { Self } pub const fn unrelated() -> Self { Self } }",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn new")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn unrelated")).toEqual(["foreign-context"]);
});
test("a generic consumer becomes required when an actual CodeMode root calls it", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "pub fn exec() { codex_protocol::spec_for_model_request(); } pub fn normalize_code_mode_identifier() {}",
    "codex-rs/protocol/src/lib.rs": "pub fn spec_for_model_request() { codex_code_mode::normalize_code_mode_identifier(); } pub fn unrelated() {}",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn spec_for_model_request")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn unrelated")).toEqual(["foreign-context"]);
});

test("session startup mentioning CodeMode cannot pull unrelated analytics into the API closure", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "pub struct CodeModeSession; pub fn exec() {}",
    "codex-rs/protocol/src/session.rs": "pub fn new_session() { let _ = codex_code_mode::CodeModeSession; publish_analytics(); } fn publish_analytics() {}",
  });
  expect(result.selected("codex-rs/protocol/src/session.rs", "fn new_session")).toEqual(["foreign-context"]);
  expect(result.selected("codex-rs/protocol/src/session.rs", "fn publish_analytics")).toEqual(["foreign-context"]);
});
test("typed serialization dispatch retains a handwritten serde implementation", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Payload; pub fn exec(value: Payload) { let _ = serde_json::to_string(&value); }",
    "codex-rs/protocol/src/lib.rs": "pub struct Payload; impl serde::Serialize for Payload { fn serialize(&self) { self.helper(); } } impl Payload { fn helper(&self) {} fn unrelated(&self) {} }",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn serialize")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn helper")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn unrelated")).toEqual(["foreign-context"]);
  // Each caller that serializes the type reaches the method, so leaving one caller out cannot hide it.
  const twice = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Payload; pub fn exec(value: Payload) { let _ = serde_json::to_string(&value); } pub fn again(value: Payload) { let _ = serde_json::to_string(&value); }",
    "codex-rs/protocol/src/lib.rs": "pub struct Payload; impl serde::Serialize for Payload { fn serialize(&self) {} }",
  });
  const method = [...twice.selections].find(([id]) => id.startsWith("codex-rs/protocol/src/lib.rs#function_item@"))![1];
  expect(new Set(method.incoming.filter(link => link.relation.startsWith("implicit handwritten serde dispatch")).map(link => link.from)).size).toBe(2);
});
test("sorting a typed collection retains its handwritten Ord comparator", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::ToolName; pub fn exec(mut names: Vec<ToolName>) { names.sort(); }",
    "codex-rs/protocol/src/lib.rs": "pub struct ToolName; impl Ord for ToolName { fn cmp(&self, other: &Self) {} } impl ToolName { fn unrelated(&self) {} }",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn cmp")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn unrelated")).toEqual(["foreign-context"]);
});
test("an unsserialized type mention cannot pull its handwritten serde branches into scope", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Payload; pub fn exec(value: Payload) { value.run(); }",
    "codex-rs/protocol/src/lib.rs": "pub struct Payload; impl serde::Serialize for Payload { fn serialize(&self) { self.unrelated(); } } impl Payload { fn run(&self) {} fn unrelated(&self) {} }",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn run")).toEqual(["required"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn serialize")).toEqual(["foreign-context"]);
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn unrelated")).toEqual(["foreign-context"]);
});
test("implicit conversions retain authored implementations of the called parameter type", async () => {
  const result = await scope({
    "codex-rs/code-mode/src/lib.rs": "use codex_protocol::Schema; pub fn exec() { Schema::object(false.into()); }",
    "codex-rs/protocol/src/lib.rs": "pub struct Schema; pub enum Properties { Bool(bool) } impl Schema { pub fn object(properties: Properties) -> Self { Self } } impl From<bool> for Properties { fn from(value: bool) -> Self { Self::Bool(value) } }",
  });
  expect(result.selected("codex-rs/protocol/src/lib.rs", "fn from")).toEqual(["required"]);
});
