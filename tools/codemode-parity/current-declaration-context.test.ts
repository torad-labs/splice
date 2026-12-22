import { describe, expect, test } from "bun:test";
import { declarationContextReason } from "./current-declaration-context";
import type { CurrentInventory, SourceUnit } from "./current-inventory";

const revision = "def35dcf1e9d26e96d542cbe87d9db15d088cb6b";
const path = "codex-rs/code-mode-protocol/src/session.rs";
const fileSha256 = "c9f5893a5dbbaedda9abc3a0a25ce2998697976f5362fc2c8069eb89546c8680";
const provider: SourceUnit = {
  id: `${path}#trait_item@8238`, file: path, kind: "trait_item", label: "CodeModeSessionProvider",
  line: 244, start: 8238, end: 10646, ownership: "ported",
  sha256: "700da47b3c098a49521ecb408aff642f2a4156374433bfd948167edc35f4db0a",
};
const options: SourceUnit = {
  id: `${path}#function_item@10055`, file: path, kind: "function_item", label: "create_session_with_options",
  line: 286, start: 10055, end: 10644, ownership: "ported",
  sha256: "80ca08d5c96a94efbff382ed174dafa371476831c56908077ea2b11a1ca52315",
};
const availability: SourceUnit = {
  id: `${path}#function_item@8373`, file: path, kind: "function_item", label: "availability",
  line: 246, start: 8373, end: 8440, ownership: "ported",
  sha256: "22cbe667993d7671886cd6110c6f132f1035ee89e527ee9a1b5601501bf22890",
};
const metrics: SourceUnit = {
  id: `${path}#function_item@8754`, file: path, kind: "function_item", label: "sample_process_metrics",
  line: 254, start: 8754, end: 8962, ownership: "ported",
  sha256: "2e9788ef40881242e02d77a1912a475fc95c92d4daeef881be724704c373ed95",
};
const defaults: SourceUnit = {
  id: `${path}#function_item@9119`, file: path, kind: "function_item", label: "default_session_options",
  line: 263, start: 9119, end: 9228, ownership: "ported",
  sha256: "466f5dec147c9c701de2a7b66b0a2861bbb4956fd41cf9406b03f3ad3092ee20",
};
const limits: SourceUnit = {
  id: `${path}#function_item@9474`, file: path, kind: "function_item", label: "create_session_with_limits",
  line: 271, start: 9474, end: 9898, ownership: "ported",
  sha256: "a9c3b2480964004587d1f4a9ad47ecd6d4ce0c3b41789ff0b2665ccf4a29b69d",
};
const bodies = [options, availability, metrics, defaults, limits];
const alias: SourceUnit = {
  id: `${path}#type_item@509`, file: path, kind: "type_item", label: "CodeModeSessionProviderFuture",
  line: 21, start: 509, end: 616, ownership: "ported",
  sha256: "2b260f7e5296ecd29f1913adfc1babd6c7fb53044eaf0699bb68d68350ffa5e0",
};
const signature: SourceUnit = {
  id: "codex-rs/core/src/tools/code_mode/response_adapter.rs#function_signature_item@182",
  file: "codex-rs/core/src/tools/code_mode/response_adapter.rs", kind: "function_signature_item", label: "into_protocol",
  line: 6, start: 182, end: 210, ownership: "ported",
  sha256: "c44b6366edcc4bc9536cee41a8abd5bfc464ecea2e09d3838bf3b482a9827320",
};

function fixture(units: SourceUnit[] = [provider, ...bodies, alias, signature]): CurrentInventory {
  return {
    schema: 2, generator: "test", sourceRevision: revision, sourceTree: "", sourceCargoLockSha256: "",
    astGrepVersion: "", discoveredCrates: [], denominatorSha256: "", grpcMethods: [], globalHelpers: [],
    units: structuredClone(units), files: [
      { path, sha256: fileSha256, gitBlob: "", discovery: "crate", units: 7 },
      { path: signature.file, sha256: "9b69ff19f937803ec58548e7357bd1f2e8c4184e128a1241e9f92b59abd978c0", gitBlob: "", discovery: "module", units: 1 },
    ],
  };
}

describe("reviewed nonwire declarations", () => {
  test("the trait accounting container retains every executable default-body obligation", () => {
    const inventory = fixture();
    const reason = declarationContextReason(provider, inventory);
    expect(reason).toContain("receives no execution PASS");
    for (const body of bodies) {
      expect(reason).toContain(body.id);
      expect(declarationContextReason(body, inventory)).toBeUndefined();
    }
  });

  test("dropping or changing a default body denies the enclosing trait context", () => {
    for (const body of bodies) {
      expect(declarationContextReason(provider, fixture([provider, ...bodies.filter(kept => kept !== body)]))).toBeUndefined();
    }
    const inventory = fixture();
    inventory.units.find(unit => unit.id === limits.id)!.sha256 = "0".repeat(64);
    expect(declarationContextReason(provider, inventory)).toBeUndefined();
  });

  test("an additional executable body cannot hide beneath a reviewed trait", () => {
    const added = { ...availability, id: `${path}#function_item@9000`, start: 9000, end: 9090 };
    expect(declarationContextReason(provider, fixture([provider, ...bodies, added]))).toBeUndefined();
  });

  test("transparent future aliases and bodyless conversion signatures do not claim execution", () => {
    const inventory = fixture();
    expect(declarationContextReason(alias, inventory)).toContain("transparent Rust type alias");
    expect(declarationContextReason(signature, inventory)).toContain("bodyless Rust trait method signature");
    expect(declarationContextReason({ ...signature, kind: "function_item" }, inventory)).toBeUndefined();
  });

  test("a declaration with the same name does not inherit exact context", () => {
    const inventory = fixture();
    expect(declarationContextReason({ ...alias, id: `${path}#type_item@9000` }, inventory)).toBeUndefined();
    expect(declarationContextReason({ ...alias, sha256: "0".repeat(64) }, inventory)).toBeUndefined();
    expect(declarationContextReason({ ...alias, kind: "struct_item" }, inventory)).toBeUndefined();
  });

  test("source revisions, full file hashes, and census membership remain binding", () => {
    const stale = fixture();
    stale.sourceRevision = "0".repeat(40);
    expect(declarationContextReason(alias, stale)).toBeUndefined();
    const edited = fixture();
    edited.files[0]!.sha256 = "0".repeat(64);
    expect(declarationContextReason(alias, edited)).toBeUndefined();
    expect(declarationContextReason(alias, fixture([provider, ...bodies]))).toBeUndefined();
  });
});
