import { existsSync, readFileSync, writeFileSync } from "node:fs";

interface Exchange {
  readonly url: string;
  readonly body: string;
  readonly authorization: string;
  /** the Content-Length header as received, "" when the body arrived chunked */
  readonly contentLength: string;
}

export interface Daemon {
  /** the port the TOML names */
  readonly toml: number;
  /** the port state/config.json names — the one that must WIN */
  readonly state: number;
  topologyStale: boolean;
  injectEnvKey: boolean;
  /** the recipe's lines between the header and the end marker, when an arm wants its own */
  recipe?: string;
  pwnedFile: string;
  /** what the ingress stand-in holds charged right now */
  charged: number;
  readonly healthPorts: number[];
  lastLaunch?: Exchange;
  lastShutdown?: Exchange;
  /** the last line a `splice peer mcp` session relayed */
  lastRelay?: Exchange;
  /** launches the daemon will answer 529 before it answers one */
  refuseLaunches: number;
  /** the words every launch is refused in (409), as the daemon refuses a launch it will not give; unset, it gives them */
  refusal?: string;
  /** the heap-ingress stand-in: a body with a length costs 1, a chunked body costs 4, and what is over the budget is
   *  answered 529. 0 turns it off. */
  ingressBudget: number;
  /** the 529s answered, whichever way they were decided */
  refused: number;
  /** launch requests received, refused or not */
  launches: number;
  /** the Content-Length of each of those launches, "" for a chunked body */
  launchLengths: string[];
  /** Drop what the last arm recorded. A method, not an assignment: an arm that cleared a field by
   *  hand would have the compiler narrow it to `undefined` and the assertion after it to `never`. */
  forget(): void;
  stop(): void;
}

/**
 * The mock daemon: ONE handler on TWO loopback ports, so "which port did the shim resolve" is
 * answered by which listener received the request rather than by a URL a stub wrote down. The
 * ports are the kernel's (port 0) — a fixed 4567 would bind whatever this machine already runs
 * there. `down` answers an EMPTY body, which is what the shim reads as "no daemon" (request()
 * returns the body on any status, and health() maps null and "" alike to "").
 */
export function startDaemon(statePath: string, gateway: string, shimVersion: string, pwnedFile: string): Daemon {
  const handler = async (request: Request): Promise<Response> => {
    const url = new URL(request.url);
    const authorization = request.headers.get("authorization") ?? "";
    const state = existsSync(statePath) ? readFileSync(statePath, "utf8").trim() : "down";
    if (url.pathname === "/health") {
      daemon.healthPorts.push(Number(url.port));
      if (state === "up" || state === "new") {
        return new Response(
          `{"ok":true,"pid":${process.pid},"version":"${gateway}","wantShimVersion":"${shimVersion}","topologyStale":${daemon.topologyStale}}\n`,
        );
      }
      if (state === "old") return new Response('{"ok":true,"version":"0.0.9","wantShimVersion":"shim-1"}\n');
      // The same release number from an earlier build: it answers a version handshake but not the line form.
      if (state === "earlier") return new Response(`{"ok":true,"version":"${gateway}","wantShimVersion":"shim-1"}\n`);
      return new Response(""); // down
    }
    if (url.pathname === "/api/daemon/shutdown") {
      daemon.lastShutdown = { url: request.url, body: await request.text(), authorization, contentLength: "" };
      writeFileSync(statePath, "down\n");
      return new Response('{"ok":true}\n');
    }
    if (url.pathname === "/api/peers/mcp-relay") {
      const contentLength = request.headers.get("content-length") ?? "";
      daemon.lastRelay = { url: request.url, body: await request.text(), authorization, contentLength };
      return new Response('{"jsonrpc":"2.0","id":0,"result":{}}');
    }
    if (url.pathname.startsWith("/launch/")) {
      daemon.launches += 1;
      const contentLength = request.headers.get("content-length") ?? "";
      daemon.launchLengths.push(contentLength);
      const busy = (): Response => {
        daemon.refused += 1;
        return new Response('{"type":"error","error":{"type":"overloaded_error","message":"gateway busy; retry"}}', { status: 529 });
      };
      if (daemon.refuseLaunches > 0) {
        daemon.refuseLaunches -= 1;
        return busy();
      }
      if (daemon.refusal !== undefined) {
        // the daemon's own refusal body (LaunchReplies.errorJson)
        return new Response(JSON.stringify({ error: daemon.refusal }), { status: 409, headers: { "content-type": "application/json" } });
      }
      const cost = contentLength === "" ? 4 : 1;
      if (daemon.ingressBudget > 0) {
        if (daemon.charged + cost > daemon.ingressBudget) return busy();
        daemon.charged += cost;
      }
      daemon.lastLaunch = { url: request.url, body: await request.text(), authorization, contentLength };
      if (daemon.ingressBudget > 0) {
        await Bun.sleep(150);
        daemon.charged -= cost;
      }
      // the daemon's line form (LaunchRecipeLines.kt), as the shim asks for it in Accept
      const hostile = daemon.injectEnvKey ? `E X$(touch ${daemon.pwnedFile})=v\n` : "";
      return new Response(`splice-launch 1\n${hostile}${daemon.recipe ?? "A true\n"}end\n`, { headers: { "content-type": "text/x-splice-launch" } });
    }
    return new Response(`unexpected daemon URL: ${request.url}\n`, { status: 404 });
  };
  const servers = [
    Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: handler }),
    Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: handler }),
  ];
  const ports = servers.map((server) => server.port);
  if (ports.some((port) => typeof port !== "number")) throw new Error("launcher test: the mock daemon took no TCP port");
  const daemon: Daemon = {
    toml: ports[0] as number,
    state: ports[1] as number,
    topologyStale: false,
    refuseLaunches: 0,
    ingressBudget: 0,
    refused: 0,
    launches: 0,
    launchLengths: [],
    charged: 0,
    injectEnvKey: false,
    pwnedFile,
    healthPorts: [],
    forget() {
      daemon.lastLaunch = undefined;
      daemon.lastRelay = undefined;
      daemon.refuseLaunches = 0;
      daemon.refusal = undefined;
      daemon.ingressBudget = 0;
      daemon.refused = 0;
      daemon.launches = 0;
      daemon.launchLengths = [];
    },
    stop() {
      for (const server of servers) server.stop(true);
    },
  };
  return daemon;
}
