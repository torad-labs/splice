// A listener the test owns binds TCP port 0 and stays open. Only callers that must publish a number
// before a bind (or keep it unbound for a refusal probe) need a reservation.
import { createSocket, type Socket } from "node:dgram";
import { existsSync, readFileSync } from "node:fs";
import { createServer } from "node:net";

const RANGE = "/proc/sys/net/ipv4/ip_local_port_range";
const [low = 32768, high = 60999] = existsSync(RANGE)
  ? readFileSync(RANGE, "utf8").trim().split(/\s+/).map(Number) : [];
// TestPorts.kt locks the lower half with JVM file locks. Tools use the upper half. If the
// kernel leaves no band below its range, use the gap above it (the JVM allocator cannot use that band).
const base = low >= 21_000 ? 20_000 : 4000;
const above = low < 5000 && high <= 65532;
const floor = above ? high + 1 : low >= 5000 ? Math.floor((low + base) / 2) : 4000;
const ceiling = above ? 65536 : low;
if (ceiling - floor < 3) {
  throw new Error(`Kernel port range ${low}-${high} leaves no room for two replay ports and a test listener above 3999`);
}

// The oracle coordinates its two fixed ports separately with a replay lock.
const oracle = floor <= 29490 && 29491 < ceiling ? 29490 : ceiling - 2;
export const ORACLE_PORTS = [oracle, oracle + 1] as const;
const given = new Set<number>(ORACLE_PORTS);
const held = new Set<Socket>();

// Bind UDP exclusively on the same number across workers, leaving TCP free for Java to bind
// and rebind. The OS releases the reservation even when the worker crashes.
function claim(port: number): Promise<Socket | null> {
  return new Promise((resolve, reject) => {
    const socket = createSocket("udp4");
    socket.once("error", (error: NodeJS.ErrnoException) => {
      socket.close();
      if (error.code === "EADDRINUSE") resolve(null);
      else reject(error);
    });
    socket.bind({ address: "127.0.0.1", port, exclusive: true }, () => resolve(socket.unref()));
  });
}

const binds = (port: number): Promise<boolean> => new Promise((done, fail) => {
  const server = createServer();
  server.once("error", (error: NodeJS.ErrnoException) => error.code === "EADDRINUSE" ? done(false) : fail(error));
  server.listen({ host: "127.0.0.1", port, exclusive: true }, () => server.close(() => done(true)));
});

export async function freePort(): Promise<number> {
  const count = ceiling - floor;
  const first = Math.floor(Math.random() * count);
  for (let offset = 0; offset < count; offset++) {
    const port = floor + (first + offset) % count;
    if (given.has(port)) continue;
    given.add(port);
    const socket = await claim(port);
    if (!socket) continue;
    try {
      if (await binds(port)) {
        held.add(socket);
        return port;
      }
    } finally {
      if (!held.has(socket)) socket.close();
    }
  }
  throw new Error(`No unclaimed loopback test port outside the kernel range ${low}-${high} (tried ${floor}..${ceiling - 1})`);
}

export const freePorts = (count: number): Promise<number[]> => Promise.all(Array.from({ length: count }, freePort));
