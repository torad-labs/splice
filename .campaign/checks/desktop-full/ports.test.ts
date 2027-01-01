// pagesGateway runs several files in parallel. A port in a written config must survive the gap before Java binds.
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";

test("two workers choosing the same candidates get distinct ports before either daemon binds", async () => {
  // Each worker has an independent module cache. Keep both alive until both have chosen a port.
  const worker = (source: string) => Bun.spawn([process.execPath, "-e", `
    import { freePort } from ${JSON.stringify(source)};
    let n = 0;
    Math.random = () => (n++ % 1024) / 1024;
    console.log(await freePort());
    await Bun.stdin.text();
  `], { cwd: import.meta.dir, stdin: "pipe", stdout: "pipe", stderr: "inherit" });
  const workers: ReturnType<typeof worker>[] = [];
  async function choose(source: string) {
    const child = worker(source);
    workers.push(child);
    const { value } = await child.stdout.getReader().read();
    return Number(new TextDecoder().decode(value));
  }
  try {
    // Start the second worker after the first TCP probe has closed, before the first worker exits.
    const campaign = "../server/lib/harness.ts";
    const tools = "../../../tools/lib/testing/ports.ts";
    const ports = [];
    for (const source of [campaign, campaign, tools, tools]) ports.push(await choose(source));
    expect(new Set(ports).size).toBe(ports.length);
    const low = process.platform === "linux"
      ? Number(readFileSync("/proc/sys/net/ipv4/ip_local_port_range", "utf8").trim().split(/\s+/)[0])
      : 32_768;
    for (const port of ports) {
      expect(port).toBeGreaterThan(0);
      if (low >= 5000) {
        const floor = low >= 21_000 ? 20_000 : 4000;
        expect(port).toBeGreaterThanOrEqual(Math.floor((low + floor) / 2));
        expect(port).toBeLessThan(low);
      }
      // The reservation itself must leave TCP free for a daemon, including a restart.
      const tcp = Bun.listen({ hostname: "127.0.0.1", port, socket: { data() {} } });
      tcp.stop(true);
    }
  } finally {
    for (const child of workers) child.stdin.end();
    await Promise.all(workers.map((child) => child.exited));
  }
});
