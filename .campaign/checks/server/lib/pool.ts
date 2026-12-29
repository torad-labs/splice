// A server whose one provider is spread over two upstreams.

import { COMMAND, MODEL, Server } from "./server.ts";
import type { Upstream } from "./upstream.ts";

/** A server on its own upstream `a` and on `b`, each asked for its health every `healthSeconds`, and each 1.5 s from
 *  its first byte so turns overlap. */
export async function bootPool(b: Upstream, healthSeconds: number): Promise<Server> {
  const srv = await Server.boot({
    upstream: { prefillMs: 1500 },
    head: (aUrl, port) => `
[providers.mock]
dialect = "openai-chat"
auth = { kind = "api-key", env = "MOCK_UPSTREAM_KEY" }
health_seconds = ${healthSeconds}

[[providers.mock.upstreams]]
name = "a"
url = "${aUrl}"

[[providers.mock.upstreams]]
name = "b"
url = "${b.url}"

[[providers.mock.models]]
id = "${MODEL}"
label = "${MODEL}"
context_window = 131072

[heads.mock]
provider = "mock"
port = ${port}
discovery_prefix = "claude-mock--"
pinned_model = "${MODEL}"
[heads.mock.claude]
command = "${COMMAND}"
`,
  });
  b.behaviour.prefillMs = 1500;
  return srv;
}
