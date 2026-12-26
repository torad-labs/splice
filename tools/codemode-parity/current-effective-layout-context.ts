import type { CurrentInventory, SourceUnit } from "./current-inventory";

// Exact review of rust-v0.179.0 immutable Git objects. This does not infer a
// private module from a public type's spelling, and never covers a method body.
const revision = "def35dcf1e9d26e96d542cbe87d9db15d088cb6b";
const sourceTree = "33f10a525b5fa7f740c5d3a99f8fa4cca1b2f65f";
const root = "codex-rs/core/src/";
const filePins = [
  ["lib.rs", "adf1f0d733abf4eb95508de2cc131b3c31680f007d5a3e1a21e650be95460ee8", "5a4a197770b9b25e70841ad1400da0900d670e3b"],
  ["tools/mod.rs", "6ed5525ced18c692e2521ff4e2098dcc336f7226073c03c2e5569fac480ffcc0", "d5517ebfea17a152b533242ce82c4caff8ff15cb"],
  ["tools/context.rs", "642dcce1a86701f2536286652258b74481a229ea30314f90fd0e74a4fa55e132", "b417ebfe760d161c08d054c773e475da117c58da"],
  ["tools/router.rs", "bf036f96fb163e156734b331da118e5fc0fa2c6dffe4eb1ce984d99fa554e0ba", "89d3a11e1fb8e24ff721a18a62e0e49aa937a390"],
  ["tools/lifecycle.rs", "1f968dbb13525f734edfb5f78588bfc593d9337a34d86ae0b6a279997860c9f1", "d5c5ce3cd6c6816e9129785406880e54655095c7"],
  ["tools/registry.rs", "713ba18cc376a577895730ad4b94f4be55d6de078fbc83bd2eb76e1530ee7360", "38face3b3bca3bc90759a7ff1e8f671db439b88d"],
  ["session/step_context.rs", "13899d1a1f279848a90771536f1c766be7528f47e4122694d726fe551c5fefba", "d2d0b10afac9eef0f0e7a44b63089424d6e62190"],
] as const;
type Reviewed = readonly [suffix: string, label: string, line: number, end: number, sha256: string];
const owners: readonly Reviewed[] = [
  ["tools/context.rs#enum_item@2287", "ToolCallSource", 60, 2731, "5e9ac75976aeeaa598c3863d361a760ba160b89b18bfa49a52ea831d8343ae00"],
  ["tools/context.rs#struct_item@11216", "FunctionToolOutput", 334, 11381, "ff483746593e962ee2f10f15f3eb483dd1ab4631c73c7842ff9547ab36890ce8"],
  ["tools/context.rs#struct_item@13472", "AbortedToolOutput", 418, 13529, "bbb6d2987075bb888ade5372c6846e28dc2165be82b3005940d0697ffa7b9197"],
  ["tools/context.rs#struct_item@15055", "ExecCommandToolOutput", 477, 15734, "29515c15697f7d6c0cd3d263a2ff6e3c3b411a8fec0af38f35ece3f55b5df8db"],
  ["tools/context.rs#struct_item@4206", "ToolInvocation", 121, 4781, "3aa168ad93ff20c7fd36513602bf34d4bd847c7a5faa5f04e77231f9023f55ec"],
  ["tools/context.rs#struct_item@6321", "McpToolOutput", 183, 6738, "6d672da51945c8c5c86a1cc750bc48a05c562626bf69cd2dc9a660e001dfa6ae"],
];
const members: readonly Reviewed[] = [
  ["tools/context.rs#enum_item@2287", "ToolCallSource", 60, 2731, "5e9ac75976aeeaa598c3863d361a760ba160b89b18bfa49a52ea831d8343ae00"],
  ["tools/context.rs#enum_variant@2317", "Direct", 61, 2323, "002c7c68468b4f550fbaa7fb8588155c58f8b5760fde69b3fe1773ae2a197ba2"],
  ["tools/context.rs#enum_variant@2329", "DirectPlaintextMessage", 62, 2351, "968f0c17d624a34804e91a9002d71b92a5976ba567eb44835ee7f3ec71b0b764"],
  ["tools/context.rs#enum_variant@2357", "CodeMode", 63, 2728, "a6e73160c97749116c6cd99702328b80e8d2c1f0676e5127a8c6a899a3da657f"],
  ["tools/context.rs#field_declaration@11252", "body", 335, 11296, "9d674ccb71aebb6e2d222531d1855ede2407d87fe81523e654ec2da5da444524"],
  ["tools/context.rs#field_declaration@11302", "success", 336, 11327, "7cbca4c5fba93a35f7181271004dff2061f6144079fe45aa6e5a8291a3486289"],
  ["tools/context.rs#field_declaration@11333", "post_tool_use_response", 337, 11378, "343753f1e3cd9f206e0af0422dcaf2c1ee83e289f80bd57a0e1cb85381de8fa3"],
  ["tools/context.rs#field_declaration@13507", "message", 419, 13526, "3219f3b28b2c25a954a3703c9e513a2219e05ae5ad84f0e48e0c2097eee4ae2c"],
  ["tools/context.rs#field_declaration@15125", "chunk_id", 479, 15145, "0be5d5b68e241646155a64e8ae4e77e848f4c6bf73424094f61d79043f576a2e"],
  ["tools/context.rs#field_declaration@15151", "wall_time", 480, 15174, "c2f521f4f157de8734ab956e20d6aaf08a328860b16681d49a2e408f3b56ed50"],
  ["tools/context.rs#field_declaration@15251", "raw_output", 482, 15288, "818f1b4ac50909fc4e1b4ddc8e429ef1e035672d51baa165470e001511035e1e"],
  ["tools/context.rs#field_declaration@15339", "max_output_tokens", 484, 15375, "cdf5c3a7b686b0bbed155206839312eacfc37b21419ec5c39e3a029b8b1f464d"],
  ["tools/context.rs#field_declaration@15381", "process_id", 485, 15408, "b0bf520e89175f0a70d707f54a83984827c17e04b4217763b9f346181598584c"],
  ["tools/context.rs#field_declaration@15414", "exit_code", 486, 15440, "5a35b72eecac9ed54a151cfc63bc2ebf06eed887ac40c60d32d1f4c63b9cdb7c"],
  ["tools/context.rs#field_declaration@15446", "original_token_count", 487, 15485, "d5c0e7a28c7ba2a44c12b524e1593bb4e0ca7a8be17f7b1181c00f1be44594ff"],
  ["tools/context.rs#field_declaration@2438", "cell_id", 65, 2453, "8dac9a9fac81b120729b6939b6002c0533b2e83475bc60975257edce619e40e8"],
  ["tools/context.rs#field_declaration@2693", "runtime_tool_call_id", 69, 2721, "2101a6eaef0bfdd1eede2bb65ba5723d78160b635eecd11aab224609f0c8a863"],
  ["tools/context.rs#field_declaration@4238", "session", 122, 4263, "8731edc775a579cde9503434e577a93e9931ddb0c6a7841d999f2c568f2eb07b"],
  ["tools/context.rs#field_declaration@4269", "step_context", 123, 4310, "0d56d4f63d579a43a233731a88cebe0100537b9ee7d8627366440c299f827c7d"],
  ["tools/context.rs#field_declaration@4316", "cancellation_token", 124, 4357, "2f3cdd07e2a134b4ede0b448efc48347cc5d70ef57039c1b7f84cdbbe9bd119f"],
  ["tools/context.rs#field_declaration@4363", "tracker", 125, 4397, "52fef3766165ddcd4cc44d57de9871e330656bb925af5a3efaef78d73b5dea33"],
  ["tools/context.rs#field_declaration@4403", "call_id", 126, 4426, "08776de344653aa654e9c18f123141e38e58f5db0fec0af850178027fd930fb1"],
  ["tools/context.rs#field_declaration@4432", "tool_name", 127, 4455, "d6e2cbd40b09206163e29c154b85a3c2c79715ec06c212ba40e688c66f4cac63"],
  ["tools/context.rs#field_declaration@4461", "source", 128, 4487, "27806fba2d48071e516c1fb9223ac66e5cd0cd99330ba486e01ed7deeb815bf1"],
  ["tools/context.rs#field_declaration@4493", "payload", 129, 4517, "3bcdbef366512c1906498d19d18f7d206e5ce1eed4bc0917f9722ea277e3f16f"],
  ["tools/context.rs#field_declaration@4618", "native_call", 131, 4660, "f852a69bd0107a96ced66cdf12b72d8cbe4c584e3b003be04589ce444db390fe"],
  ["tools/context.rs#field_declaration@4737", "environments", 133, 4778, "0d640980d7ff4d3fba623e258514a02bc1f454853d7ce8dacca3fa9285263013"],
  ["tools/context.rs#field_declaration@6352", "result", 184, 6378, "083373fc88169e7d7db3d98a00d6a8b0f635f95502045a0cae926c0b50df8c34"],
  ["tools/context.rs#struct_item@11216", "FunctionToolOutput", 334, 11381, "ff483746593e962ee2f10f15f3eb483dd1ab4631c73c7842ff9547ab36890ce8"],
  ["tools/context.rs#struct_item@13472", "AbortedToolOutput", 418, 13529, "bbb6d2987075bb888ade5372c6846e28dc2165be82b3005940d0697ffa7b9197"],
  ["tools/context.rs#struct_item@4206", "ToolInvocation", 121, 4781, "3aa168ad93ff20c7fd36513602bf34d4bd847c7a5faa5f04e77231f9023f55ec"],
];
const executable: readonly Reviewed[] = [
  ["tools/context.rs#function_item@11413", "from_text", 341, 11645, "357a89741d9f8d9aed12a609bfcb560deee2221894896ef80cfba757008a57ee"],
  ["tools/context.rs#function_item@11651", "from_content", 349, 11892, "1dbbe596fd357b0fcb763be0b219439dc770ae7364318cd691dd5906e48f433f"],
  ["tools/context.rs#function_item@11941", "log_output", 362, 12062, "1cc4c33ffd981a60a2db3e639a9ebea9d19a8a3c103d1d9d713788ef869f6890"],
  ["tools/context.rs#function_item@12068", "success_for_logging", 366, 12150, "e63832f9a3aafe5105e7a11bc0287caeff19a12aa9f526cc2af658b51838570e"],
  ["tools/context.rs#function_item@12156", "to_response_item", 370, 12331, "0ed36ae2c4aa1fb8ef99102f3beff94bde1cbf267ff831c27e6c5ee5eaced03c"],
  ["tools/context.rs#function_item@13312", "code_mode_result", 413, 13468, "e0a66f48a63a35092a8ec4b0e492323608a4d321b812a73dcd8f2d59a20feb7c"],
  ["tools/context.rs#function_item@13560", "by_user", 423, 13792, "6bd19688df6e0b4a3261c5b14dbd687f6a34839bda58d999f89f7aa6165cb7ba"],
  ["tools/context.rs#function_item@13798", "user", 430, 13934, "e080d03368689d9487e41cdde68487dcc352f4f17cd2e1d2653afbf7324e4f92"],
  ["tools/context.rs#function_item@13940", "exec_command", 436, 14097, "366a35527f255a3059a74f76a56db0a5fe2b8141a3772cbdaa58029f01b03500"],
  ["tools/context.rs#function_item@1593", "boxed_tool_output", 40, 1721, "ac02309183bd60e773d73aa5c0163e90622bed9a63101e42aa4ecbad70810938"],
  ["tools/context.rs#function_item@17304", "code_mode_result", 546, 18680, "eb5bf6b8817d95a06861b165e541d0c5bedb19d468bf92fe96a56facaefb9397"],
  ["tools/context.rs#function_item@19055", "truncated_output", 590, 19209, "448415560a4f4fb1816c5e1ae03ecc24de5243e9cab0532aabc7daf842e6f570"],
  ["tools/context.rs#function_item@19215", "truncated_output_with_policy", 594, 19382, "f2bf8d314d7f0931cc68bb7f1b045ef75acb9729fb983c2c86bf51a4b6990ad5"],
  ["tools/context.rs#function_item@21534", "function_tool_response", 653, 22350, "71fca54d628c0421fbf789798c297c4375c2d77317ca94960f32a2136105679e"],
  ["tools/context.rs#function_item@3283", "single_id", 91, 3820, "471bf8f6d8518342d98f944c81418f889c890b47a6badb80d75e09adb734e528"],
  ["tools/context.rs#function_item@3826", "hook_ids", 106, 4185, "fa84be921eb5300db7b0b0e1677588420969b2758b0bc977ca4dbf4a74030dac"],
  ["tools/context.rs#function_item@5328", "originating_call", 151, 6293, "bd8ecfb12d89029d6990518a2ac249d14ae0f9f2328b63bed9fbd899a8d9d7c5"],
  ["tools/context.rs#function_item@7764", "code_mode_result", 226, 7889, "2bdd76221b7980bbfb8060b1f7f29e3d820637db37579615d0e0b876ee52dd7a"],
  ["tools/lifecycle.rs#function_item@4380", "notify_tool_finish", 126, 4729, "7f6c1d24a76e16b2aaddb68c879474188fef1c25e8ddd84da4230fb3741c1368"],
  ["tools/lifecycle.rs#function_item@4731", "notify_tool_aborted", 138, 5062, "e4e8611c9b598a85ee1755178696002c11731cfad0364621120d9b01a02cdc32"],
  ["tools/lifecycle.rs#function_item@5064", "notify_tool_finish_parts", 156, 5838, "97d023cd0a2c05235cf6f43b303985d17f7ae8fd6eb4a580a28d78788c4821bb"],
  ["tools/lifecycle.rs#function_item@5840", "extension_tool_call_source", 180, 6296, "b5dc66c3b1d057f4ad07a50c0128be5c24d70060c5b78355f3af656094cceada"],
  ["tools/lifecycle.rs#function_item@709", "notify_tool_start", 21, 2886, "426ba18ec24178b767472ae2788c7a76b72a9ed682d342a331eaa844311d97d1"],
  ["tools/registry.rs#function_item@10892", "preserve_hook_selector", 283, 11543, "8ba7aa7d897acca34d886d7da60046de0c52a0255c43cd735d8d1c163d5bd294"],
  ["tools/registry.rs#function_item@13316", "code_mode_result", 351, 13498, "4191a6a6b0caf85308ca559fb919a7565829ea4f4d494857081abb705fb87d39"],
  ["tools/registry.rs#function_item@14270", "code_mode_result", 385, 14397, "28a7b6f85f270d6eaae6483d79c10f48c66ab32c66a56238558b5800924ee60f"],
  ["tools/registry.rs#function_item@14403", "into_code_mode_result", 389, 14550, "9b6b728a5b194651038d3e23c8f2ce1baeb19d0a02216730703ad0ee83346206"],
  ["tools/registry.rs#function_item@16642", "spec", 450, 16877, "0b28ad923e4d198d73f43c4eec40657bff42ba4ab7205555d497406d063cae14"],
  ["tools/registry.rs#function_item@16883", "code_mode_spec_override", 458, 17323, "ae86b1025f534e4025ece652c7f2dbf87e0ee757895c842cb00afcbf3838ae1f"],
  ["tools/registry.rs#function_item@19595", "prepare_tool", 526, 20088, "d8083a09d8120f0eeda0babd5a4f438460aab3ca20b842d5a1152829e5454c90"],
  ["tools/registry.rs#function_item@22168", "prepend_trusted", 613, 22746, "a96703553c60ef4ce4ac07205e435b9e8780eca05549613396a77ea90d7ed3ca"],
  ["tools/registry.rs#function_item@24714", "entries", 685, 24819, "1e5655a40b9cee9d5ee170ece31b168047edc9229ce9557720689ce9be5ffff4"],
  ["tools/registry.rs#function_item@27656", "registered_tool", 767, 27807, "26871182c47416fd15c031765e88d5b33f65f86b14b54fa50410ee896a70176c"],
  ["tools/registry.rs#function_item@28418", "supports_parallel_tool_calls", 792, 28683, "43bccbcd36c707fc56855ef5d571d64bbee064295fc3b75d556153a1ea265fb2"],
  ["tools/registry.rs#function_item@28827", "dispatch_any_with_state", 801, 45519, "f78ebc5f6459813714f0923139e1c67defa5e3ec5fb1e2008244117fec23930c"],
  ["tools/registry.rs#function_item@3675", "immutable_spec", 90, 3746, "795b3722d0253e6a894b3c44c448ca27f323f439d7cb6c7f8431bc71290d502a"],
  ["tools/registry.rs#function_item@3846", "code_mode_spec", 95, 3911, "3e8db690fa2ca8b23c6b753f196e14db3f3de0d611a68043619c6282d1f1d429"],
  ["tools/registry.rs#function_item@4174", "cached_code_mode_definitions", 102, 4416, "c696038626f5d9a1236967aa95de2e9297ed664a9aae6dded68c482ca80a4ea3"],
  ["tools/registry.rs#function_item@45523", "notify_tool_finish_if_unclaimed", 1201, 45856, "c5629d9ab52694d5b44b19be0862074fcd55153b4516bb9c71ce2809e77a281b"],
  ["tools/registry.rs#function_item@45858", "handle_any_tool", 1214, 47178, "b592896e30f779753407b481967b20bda8e28280bcbdd9a96275fa71002b9dd7"],
  ["tools/registry.rs#function_item@47303", "apply_pre_tool_use", 1260, 48794, "043ad34d244db38f77914ef48ab529a0d8fefaee8247c319bd461a86e548522f"],
  ["tools/registry.rs#function_item@4760", "is_third_party_tool", 117, 4819, "35e8f04aeda14d53e7bd92246e9d1ed52362fce898b05569a2236415c84599c8"],
  ["tools/registry.rs#function_item@48875", "apply_post_tool_use", 1307, 49610, "bd5f3db2b53d4cefa5726b800b093f48b8eb21cc645a45a59530cbeb7cd4ab51"],
  ["tools/registry.rs#function_item@49612", "function_post_tool_use_payload", 1332, 51422, "8898fc6ad228ce3389c27ee1e3689723057bf48ca1a0ea0362161555e41d9d83"],
  ["tools/registry.rs#function_item@51424", "function_hook_tool_name", 1382, 52302, "cbee1f33b623265fda3eb7ee1e6aa2258eec962d22423fc6006768f31c6d550d"],
  ["tools/registry.rs#function_item@52304", "function_hook_tool_input", 1406, 52552, "0093e3a8b9e482f4b8b23de4433d93c25f447bd8dc88ea09c2f93f4267b4f049"],
  ["tools/registry.rs#function_item@52554", "unsupported_tool_call_message", 1414, 52818, "84ed6b86bb55b2cbf7b65a0f7c7f9607d7d5d2743dba53a8dd4e190969e02b3a"],
  ["tools/registry.rs#function_item@6051", "post_tool_use_payload", 158, 6264, "84c12a3b4671684923b6dfef67de4b938f455144bb489904e14238a3021a65aa"],
  ["tools/registry.rs#function_item@6270", "pre_tool_use_payload", 166, 6656, "cff0fb5d769e0d6c0015b8787466e2e1c7a965b483f26d3d3198336e10e0a9e1"],
  ["tools/registry.rs#function_item@6892", "pre_tool_use_cwd", 180, 7042, "9829c294f43f97f210428322b2e28c739bd37ff65b3962fc49868d936d6f83f8"],
  ["tools/registry.rs#function_item@7262", "with_updated_hook_input", 191, 7490, "4a2e425ed638f8b14bc8ffdb411cec42ff4493886e89e7e883b92b45435e35c3"],
  ["tools/registry.rs#function_item@7667", "with_updated_function_input", 205, 10824, "d99dd79c1afe3816495d3d625c2fd572ad08a8ff9efbaa49e4f8fe201e5f5766"],
  ["tools/router.rs#function_item@10455", "tool_supports_parallel", 291, 10635, "8a58de73bcb748e164daf866439627783da391dbe4c3364e37b704171bd25e41"],
  ["tools/router.rs#function_item@10641", "registered_tool", 297, 10783, "aef0fce9bcc3ceb52a8b2e99eaf4ef638475c31b28f3a299393e0fa4e9d2f9fe"],
  ["tools/router.rs#function_item@15240", "dispatch_tool_call_with_code_mode_result", 406, 15838, "4f2d91940496dc7fb9ab7ce0c41f6b5e7a0c39427b8e04c4e4329000b83453f2"],
  ["tools/router.rs#function_item@15935", "dispatch_tool_call_with_state", 429, 16566, "219f723e206c6470ac667125c4c43d1d1813b97c0b189141372aa48badd07053"],
  ["tools/router.rs#function_item@16613", "dispatch_tool_call_with_code_mode_result_inner", 452, 19020, "57889ebb7e83e1840ed60ae9d29d1c5c89be84b6899a44c127fdd8b3b49e8175"],
  ["tools/router.rs#function_item@2576", "fmt", 66, 2845, "6899f655cfd5f7fec49226542f7d7e1cc796dbf8d355dafc1473cec6cbf06141"],
  ["tools/router.rs#function_item@3409", "tool_log_payload", 94, 3678, "08bd6189b71f25ea9dee5409f81259f9f2ff34f1f6edd7109c9e206aa3bbbbe7"],
  ["tools/router.rs#function_item@6087", "tool_mode", 179, 6160, "0ff6e4968796c73b019e2d828a6f9d1dc11aa8da2723ca49e1e573dea8531e32"],
  ["tools/router.rs#function_item@6246", "requires_code_mode_worker", 184, 6386, "35946258379c35b77091c10485143b4a63d3a33561de61c4d1ba2567d899027a"],
  ["tools/router.rs#function_item@6473", "code_mode_tool_names", 189, 6588, "fcf0d8ebc7405b5be3cd59dce67e886755e62f0f4982c32bd94ee7c8af57996f"],
];
const allowedKinds = new Set(["struct_item", "enum_item", "enum_variant", "field_declaration"]);
const executableFiles = new Set(executable.map(row => row[0].split("#")[0]!));

function matches(unit: SourceUnit | undefined, proof: Reviewed): boolean {
  const [suffix, label, line, end, sha256] = proof;
  const [file, declaration] = suffix.split("#");
  const [kind, start] = declaration!.split("@");
  return !!unit && unit.id === root + suffix && unit.file === root + file && unit.kind === kind &&
    unit.label === label && unit.line === line && unit.start === Number(start) && unit.end === end &&
    unit.sha256 === sha256 && unit.ownership === "ported";
}

/** Only these reviewed representations are private; their observable projections remain required. */
export function effectiveLayoutContextReason(unit: SourceUnit, inventory: CurrentInventory): string | undefined {
  if (!allowedKinds.has(unit.kind) || inventory.sourceRevision !== revision || inventory.sourceTree !== sourceTree) return undefined;
  const proof = members.find(row => unit.id === root + row[0]);
  if (!proof || !matches(unit, proof)) return undefined;
  const bound = new Map<string, SourceUnit>();
  for (const found of inventory.units) {
    if (bound.has(found.id)) return undefined;
    bound.set(found.id, found);
  }
  if (!matches(bound.get(unit.id), proof)) return undefined;
  for (const [file, sha256, gitBlob] of filePins) {
    const entries = inventory.files.filter(entry => entry.path === root + file);
    if (entries.length !== 1 || entries[0]!.sha256 !== sha256 || entries[0]!.gitBlob !== gitBlob) return undefined;
  }
  const containers = owners.map(owner => bound.get(root + owner[0]));
  if (owners.some((owner, index) => !matches(containers[index], owner))) return undefined;
  const parent = containers.find(owner => owner!.file === unit.file && owner!.start <= unit.start && unit.end <= owner!.end);
  if (!parent) return undefined;
  // Selected behavior cannot disappear or be relabeled context to obtain layout context.
  if (executable.some(method => !matches(bound.get(root + method[0]), method) ||
    bound.get(root + method[0])!.foreignScope?.state !== "required")) return undefined;
  const selected = inventory.units.filter(entry => entry.kind === "function_item" &&
    executableFiles.has(entry.file.slice(root.length)) && entry.foreignScope?.state === "required");
  if (selected.length !== executable.length || selected.some(entry => !executable.some(method => entry.id === root + method[0]))) return undefined;
  if (inventory.units.some(entry => entry.kind === "function_item" && containers.some(owner =>
    owner!.file === entry.file && owner!.start <= entry.start && entry.end <= owner!.end))) return undefined;
  return "Exact effectively crate-private nonwire Rust representation for " + parent.label +
    ". Immutable core lib.rs keeps tools private; tools/mod.rs restricts context and router to the crate. " +
    "The only ToolCallSource reexport remains inside that restricted router. These exact owners have no serde/JSON/V8/FFI layout conversion; " +
    "the nested serialized UnifiedExecCodeModeResult and protocol/extension DTOs are separate obligations. " +
    "All 62 exact selected executable declarations, including dispatch, explicit result projection and extension conversion, remain required with their original hashes. " +
    "This representation receives no execution PASS. Owner: " + parent.id + "; source hash: " + parent.sha256 + ".";
}

