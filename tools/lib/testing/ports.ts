// Loopback ports for a program that has to be told its port before it binds.
//
// A port read off a listener on port 0 comes from the range the kernel also gives to every other port-0 listener and
// every outgoing connection, so it can be taken between its release and the program's own bind: main's CI lost two of
// ten runs that way on Dec 29, 2026. The kernel gives out nothing below that range. TestPorts.kt does the same in Kotlin.
import { existsSync, readFileSync } from "node:fs";
import { createServer } from "node:net";

const RANGE = "/proc/sys/net/ipv4/ip_local_port_range";
// Linux's default, and below macOS's 49152.
const DEFAULT_START = 32_768;
const start = existsSync(RANGE) ? Number(readFileSync(RANGE, "utf8").trim().split(/\s+/)[0]) : DEFAULT_START;
// A range widened to nearly every port leaves none the kernel can't give.
const ceiling = start > 5_000 ? start : DEFAULT_START;
// One build machine's range starts at 10240, which leaves nothing above 20000.
const floor = ceiling > 21_000 ? 20_000 : 4_000;

/** What this process gave out: several daemons start side by side, and a port stays free until its daemon binds. */
const given = new Set<number>();

const binds = (port: number): Promise<boolean> => new Promise((done, fail) => {
  const server = createServer();
  server.once("error", (error: NodeJS.ErrnoException) => error.code === "EADDRINUSE" ? done(false) : fail(error));
  server.listen({ host: "127.0.0.1", port, exclusive: true }, () => server.close(() => done(true)));
});

/** A port nothing listens on, never given out twice by this process. */
export async function freePort(): Promise<number> {
  for (;;) {
    const port = floor + Math.floor(Math.random() * (ceiling - floor));
    if (given.has(port)) continue;
    given.add(port);
    if (await binds(port)) return port;
  }
}

export const freePorts = (count: number): Promise<number[]> => Promise.all(Array.from({ length: count }, freePort));
