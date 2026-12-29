import type { CurrentInventory, SourceUnit } from "./current-inventory";

// Independently reviewed against immutable rust-v0.179.0 Git objects. These are
// transparent Rust aliases, trait accounting containers, or bodyless signatures.
// A source-hash change requires renewed review; names or kinds alone grant nothing.
const reviewedRevision = "def35dcf1e9d26e96d542cbe87d9db15d088cb6b";
type DeclarationProof = {
  id: string; file: string; kind: string; sha256: string; fileSha256: string;
  executableMembers: Array<{ id: string; sha256: string }>;
};
/** A file and its hash, then each declaration (`kind@start`), its hash and the functions with a body inside it. */
type ReviewedFile = readonly [file: string, fileSha256: string, declarations: ReadonlyArray<readonly [suffix: string, sha256: string, members: ReadonlyArray<readonly [suffix: string, sha256: string]>]>];
const reviewedFiles: readonly ReviewedFile[] = [
  ["codex-rs/analytics/src/facts.rs", "bc7dad81cfa89f6e950939f2577bca2a07406af663a75625b28f6fed47bd4d4f", [
    ["trait_item@6992", "8716587fab6c6e6c2c8ce7cb1ba4ea760ffedc801d485d8ea392b43f6f3e66db", []],
  ]],
  ["codex-rs/code-mode-protocol/src/session.rs", "c9f5893a5dbbaedda9abc3a0a25ce2998697976f5362fc2c8069eb89546c8680", [
    ["function_signature_item@7582", "2c0ef505f77f1a9d95d31cac6be065e4514c8f00d0cd2842475d16cc89c62505", []],
    ["function_signature_item@8968", "38061524371cd206564a5cff7a0f89b729954dc2b383a58dc4400cf48466074d", []],
    ["trait_item@6718", "9cbc08e0f5f06df9d3e262c5bc27f94cc9a83c64d7fed52f889d6ab7807f4034", [
      ["function_item@6915", "bf05fcb44e5f4dae763c13b93a58f76ee6616d2a8e61bf3cea84ce6e7b9697c6"],
    ]],
    ["trait_item@8238", "700da47b3c098a49521ecb408aff642f2a4156374433bfd948167edc35f4db0a", [
      ["function_item@10055", "80ca08d5c96a94efbff382ed174dafa371476831c56908077ea2b11a1ca52315"],
      ["function_item@8373", "22cbe667993d7671886cd6110c6f132f1035ee89e527ee9a1b5601501bf22890"],
      ["function_item@8754", "2e9788ef40881242e02d77a1912a475fc95c92d4daeef881be724704c373ed95"],
      ["function_item@9119", "466f5dec147c9c701de2a7b66b0a2861bbb4956fd41cf9406b03f3ad3092ee20"],
      ["function_item@9474", "a9c3b2480964004587d1f4a9ad47ecd6d4ce0c3b41789ff0b2665ccf4a29b69d"],
    ]],
    ["type_item@509", "2b260f7e5296ecd29f1913adfc1babd6c7fb53044eaf0699bb68d68350ffa5e0", []],
  ]],
  ["codex-rs/code-mode/src/grpc_session/transport.rs", "5283163cc6f2c6f676b868a083c674a07f6f6b87295e749d1e81c3d41d4243f6", [
    ["type_item@679", "5c5ad617a944e6644d5b91667a2571cd93d82764e28e326667441967f55a3c01", []],
  ]],
  ["codex-rs/core/src/tools/code_mode/response_adapter.rs", "9b69ff19f937803ec58548e7357bd1f2e8c4184e128a1241e9f92b59abd978c0", [
    ["function_signature_item@182", "c44b6366edcc4bc9536cee41a8abd5bfc464ecea2e09d3838bf3b482a9827320", []],
    ["trait_item@154", "37432b4c056acb07141cd23aeff03bf0520312fe1c7a1ae4efb23c075848ae80", []],
  ]],
  ["codex-rs/core/src/tools/context.rs", "642dcce1a86701f2536286652258b74481a229ea30314f90fd0e74a4fa55e132", [
    ["type_item@1723", "af1ccf2e96907411b69e5cd5db7b10f41bf9a39e48ad2a4bbd201f44c7da1008", []],
  ]],
  ["codex-rs/core/src/tools/registry.rs", "713ba18cc376a577895730ad4b94f4be55d6de078fbc83bd2eb76e1530ee7360", [
    ["trait_item@3208", "b02da4273819047c7ca234eb57ad1944b2de1c615e2fb08f0951b9bb68aac05a", [
      ["function_item@3373", "bfb83eda4d24907b70e483841cba119c835f63b743ca77a8bb7089046e7f19b3"],
      ["function_item@3522", "9114efda4ef660b3d5227114e5c54c19ad3de8ccf92b1116e04666eb999b4b83"],
      ["function_item@3675", "795b3722d0253e6a894b3c44c448ca27f323f439d7cb6c7f8431bc71290d502a"],
      ["function_item@3846", "3e8db690fa2ca8b23c6b753f196e14db3f3de0d611a68043619c6282d1f1d429"],
      ["function_item@4174", "c696038626f5d9a1236967aa95de2e9297ed664a9aae6dded68c482ca80a4ea3"],
      ["function_item@4509", "5c09dcc2913bd7fa10e916f57bd2388c9d54a4c80f5e1fc3813bf9b6366c4988"],
      ["function_item@4760", "35e8f04aeda14d53e7bd92246e9d1ed52362fce898b05569a2236415c84599c8"],
      ["function_item@4891", "786a324d67348b5c0cc5a2be5fd8627e04df15992dc41317313709fa7facf660"],
      ["function_item@5153", "ed78df28494d23cb158e9e052aea799d67f7b19304f2c3b742079b72c5220282"],
      ["function_item@5307", "f9709079f3b50d30132d495fe47cdf337015f3ae9485c2813c7e4a564d569723"],
      ["function_item@5458", "b4305e9fe1fe37272f3a0156e249c0e2daa2c4acb8a0dd05676188a7e3da7ecb"],
      ["function_item@5580", "2f8cd127601867e0856f6384e59570a9a6539652521f1d87dc380eea0eca640d"],
      ["function_item@5770", "509c400d9c96e812ef9b8182c1d4fa25c20e5578c1d924cbad304ea022bd8652"],
      ["function_item@5953", "8411f70d7f95ea2c15e8664f4b06cac5b6cecdf08ed8d6c46e8d8c967b7f029c"],
      ["function_item@6051", "84c12a3b4671684923b6dfef67de4b938f455144bb489904e14238a3021a65aa"],
      ["function_item@6270", "cff0fb5d769e0d6c0015b8787466e2e1c7a965b483f26d3d3198336e10e0a9e1"],
      ["function_item@6892", "9829c294f43f97f210428322b2e28c739bd37ff65b3962fc49868d936d6f83f8"],
      ["function_item@7262", "4a2e425ed638f8b14bc8ffdb411cec42ff4493886e89e7e883b92b45435e35c3"],
      ["function_item@7567", "d1fe252e74e77f6e8f80848c54f2c28573aad76becbe10646a71aa6f5d988a5c"],
    ]],
  ]],
  ["codex-rs/ext/extension-api/src/contributors.rs", "bd23e8e0d9e9187781cc6262b7e1780841b9eda6114d3e78cf9bfe7f3ab7e848", [
    ["type_item@2944", "bef4a371b8e00a35e13e22b10a34e98b08dc8228601180c2d2a5759b7145bc8f", []],
  ]],
  ["codex-rs/rollout-trace/src/model/mod.rs", "0bcf5c6a84af867812136021d39c7bf5e05c5a22c0d4f9ce0b3a56dafe3dc0f8", [
    ["type_item@1113", "295906433d5e5d017affd36258abf0d8e25f045838f6574437364b3bb4f6dcd8", []],
    ["type_item@1224", "70768415b602aa95398d5a1eb03cd60f1bc5e27cf3c9be9b182c1212f7107dcd", []],
    ["type_item@619", "7dd2c82e71096e9fac4eff030f4006789713c5be8121d01a6ac581956fff2649", []],
    ["type_item@822", "7a39057bee9ef05c4033abb8d6a3558aff45dec57748b9aa7fc6a5b9a4fe6e5a", []],
  ]],
  ["codex-rs/tools/src/tool_executor.rs", "d8f57fd6e12cb29e9d07840929451ca4744f89fe4388132e2acc8cc24e0841fa", [
    ["function_signature_item@4414", "50fd0e6014556edf3ae9f41cbcb2cddd6cec54b9949ded804e9fbe586b456c8d", []],
    ["function_signature_item@4452", "8bcacca9c80c8459a675467a8f3ecb1893eb221009a96a456ccd34875433a703", []],
    ["function_signature_item@5761", "d8fc5fbaaa3dd6d21e8b6d0a309f3e2a97c610756be333b698b457bd5af8b1da", []],
    ["type_item@281", "8209fb4fa7677e2a5950e85f86ea5eefdb8df287941c680b5ded5f56f6b37828", []],
  ]],
  ["codex-rs/tools/src/tool_output.rs", "ac89449a170f5b3c1c6fb83136cee8d7c3712a7054c19b585f67db8275ee53f8", [
    ["function_signature_item@1014", "50242a5505278f86f777643f7b01a8d36cc764bc1efa208fbc9d19e2d33cb9a9", []],
    ["function_signature_item@2085", "f7cdca94b628a3d98c8b73e91d60fbb4fd0422d9f0100ca12434e1217b0a6b09", []],
    ["function_signature_item@977", "3d26080851c9380f3a740a13ac6e802654c3f080129d5214405693ef04b666f1", []],
    ["trait_item@599", "5f1c405f9d30e70ba683faf9901067146cfccce4db82c8fdbd998ffb2cc99718", [
      ["function_item@1136", "d4ef1f5c0084910435536e436cae68a8f68e553cdbd30f3d7266805e8030d966"],
      ["function_item@1387", "be917ee313006ffb5e1748d27366dd66ab24f831d60bf188c3a90e91ee91cfb1"],
      ["function_item@1616", "e8f5407600014e20c78c8e89ab2b836650a5b6aec6a49825a1b4c0d7d1c940ea"],
      ["function_item@1774", "0552bb86d9253362d88a2326ae64bf285dd6f360cbfb28561b9ecc842ee9249d"],
      ["function_item@2002", "8fc626536bae4c85aca85d6a3b9734cd780ba0f0317505f91a2b37a0153bdd73"],
      ["function_item@2268", "2d22309ef34610240b8d25d36bc637d2517a36d86ab9a03457d6ea18b703f919"],
      ["function_item@2515", "2e8fe176440348cc92a44a6e51037b40071421068be91ecc5702f3fb998c7d64"],
      ["function_item@2668", "5e5316d40149baaae2a31f69d9b328780c8202759e9c49ad010b8215ef12db70"],
      ["function_item@3012", "86253294973c18d7810e29d208a2c506f007b9294890c25f13c22556254507b0"],
      ["function_item@3164", "64c9434e8d68abbc0abd39d3e14986cc27e7a31a4cd6ddf5b9eacd712ea30018"],
      ["function_item@3699", "be7dc98ab52367a82bbc4afbfdd1d000885e4bb3c9a3f6d8c3f882060bb6180d"],
      ["function_item@3908", "74439006b8258fbe1de5860c73370647e9afdc15a4be34d39cdc02ed5cde4bba"],
      ["function_item@4215", "164836e1c742b9ac932eb6d149d10f084f6a62910a5ab297a8abc1fca98415ad"],
      ["function_item@4433", "74b9c4bef970b8b7d6ae9cef9a870985b902d7d05bf4f3ebd5522b0ceffd91b3"],
    ]],
  ]],
];
const reviewed: DeclarationProof[] = reviewedFiles.flatMap(([file, fileSha256, declarations]) => declarations.map(([suffix, sha256, members]) => ({
  id: `${file}#${suffix}`, file, kind: suffix.split("@")[0]!, sha256, fileSha256, executableMembers: members.map(([member, sha256]) => ({ id: `${file}#${member}`, sha256 })),
})));

/** Source declarations do not execute. Default bodies and concrete implementations
 * retain their own source-unit obligations; this predicate cannot cover them. */
export function declarationContextReason(unit: SourceUnit, inventory: CurrentInventory): string | undefined {
  if (inventory.sourceRevision !== reviewedRevision || !["trait_item", "type_item", "function_signature_item"].includes(unit.kind)) return undefined;
  const proof = reviewed.find(entry => entry.id === unit.id && entry.file === unit.file && entry.kind === unit.kind && entry.sha256 === unit.sha256);
  if (!proof || !inventory.files.some(file => file.path === proof.file && file.sha256 === proof.fileSha256)) return undefined;
  if (!inventory.units.some(entry => entry.id === unit.id && entry.kind === unit.kind && entry.sha256 === unit.sha256)) return undefined;
  const bodies = inventory.units.filter(member => member.file === unit.file && member.kind === "function_item" && unit.start <= member.start && member.end <= unit.end);
  if (bodies.length !== proof.executableMembers.length || proof.executableMembers.some(body => !bodies.some(member => member.id === body.id && member.sha256 === body.sha256))) return undefined;
  const form = unit.kind === "trait_item" ? "Rust trait declaration/accounting container" : unit.kind === "function_signature_item" ? "bodyless Rust trait method signature" : "transparent Rust type alias";
  return `Reviewed exact nonwire ${form}: ${unit.id}. Its source bytes and complete defining-file hash are retained. This declaration supplies no executable body or separate serialized value and receives no execution PASS. Every concrete implementation and every default function body remains a separately inventoried obligation; executable members retained under this declaration: ${proof.executableMembers.map(body => body.id + "@" + body.sha256).join(", ") || "none"}.`;
}
