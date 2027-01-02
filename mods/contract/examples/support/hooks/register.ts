// A mod whose manifest uses every field: harness tools it answers here, Splice tools a worker answers, and hook
// settings. ../.splice-mod/mod.json is the part to read.
import type { Register } from "../../../index.ts";

export const register: Register<"serve"> = on => {
  on("turn.complete", async ($, e) => { $.log(`turn ended: ${e.outcome}`); });
  on("tool.call", { tool: "hours" }, async () => ({ content: [{ type: "text", text: "Monday to Friday, 9 to 17." }] }));
  on("tool.call", { tool: "handover" }, async () => ({ content: [{ type: "text", text: "A person will answer." }] }));
};
