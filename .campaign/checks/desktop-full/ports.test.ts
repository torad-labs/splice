// pagesGateway runs several files in parallel. A port in a written config must survive the gap before Java binds.
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { Splice, freePort } from "../server/lib/harness.ts";

const low = process.platform === "linux"
  ? Number(readFileSync("/proc/sys/net/ipv4/ip_local_port_range", "utf8").trim().split(/\s+/)[0])
  : 0;

// The shared allocator has no low pool on machines with a very wide ephemeral range.
test.skipIf(low <= 5000)("neither the head nor the control port can be reassigned by a port-zero listener", async () => {
  const head = await freePort();
  const daemon = await Splice.create(`[heads.example]\nport = ${head}`);
  try {
    expect(daemon.controlPort).not.toBe(head);
    expect(head).toBeLessThan(low);
    expect(daemon.controlPort).toBeLessThan(low);
  } finally {
    await daemon.dispose();
  }
});

test.skipIf(process.platform !== "linux")("two workers choosing the same candidates get distinct ports before either daemon binds", async () => {
  // Each worker has an independent module cache. Keep both alive until both have chosen a port.
  const worker = () => Bun.spawn([process.execPath, "-e", `
    import { freePort } from "../server/lib/harness.ts";
    let n = 0;
    Math.random = () => (n++ % 1024) / 1024;
    console.log(await freePort());
    await Bun.stdin.text();
  `], { cwd: import.meta.dir, stdin: "pipe", stdout: "pipe", stderr: "inherit" });
  const workers: ReturnType<typeof worker>[] = [];
  async function choose() {
    const child = worker();
    workers.push(child);
    const { value } = await child.stdout.getReader().read();
    return Number(new TextDecoder().decode(value));
  }
  try {
    // Start the second worker after the first TCP probe has closed, before the first worker exits.
    const first = await choose();
    const second = await choose();
    expect(first).toBeGreaterThan(0);
    expect(second).toBeGreaterThan(0);
    expect(second).not.toBe(first);
  } finally {
    for (const child of workers) child.stdin.end();
    await Promise.all(workers.map((child) => child.exited));
  }
});
