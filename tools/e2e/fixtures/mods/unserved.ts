import type { Register } from "../../../../mods/contract/index.ts";

export const register: Register<"full"> = (on) => {
  on("command.run", { command: "probe" }, async (_$, event) => ({ text: `Probe: ${event.args}` }));
  on("launch.prepare", async () => { throw new Error("unserved launch.prepare ran"); });
  on("session.start", async ($, event) => {
    $.log(`observed session.start: ${event.session}`);
  });
};
