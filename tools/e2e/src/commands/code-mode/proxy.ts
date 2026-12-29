import { dumps, isPyObj, loadsBytes, obj, type PyObj, type PyValue } from "../../compat/python-json.ts";
import { type Methods, type Request, type UpstreamConnection } from "../../compat/python-http.ts";
import {
  get, hashKey, isHTTPException, isOSError, isTypeError, isValueError, iter, pyEq, pyIn, pyInt, pyName, sub,
  truthy, ValueError,
} from "../../compat/python-values.ts";
import {
  MAX_REQUESTS, INPUT_BUDGET, OUTPUT_BUDGET, MAX_BODY, EXEC_TOOL, declaredTools, int, isExactInt,
} from "./protocol.ts";
import { probeSeams } from "./probe.ts";

export class Budget {
  requests = 0;
  // Token counts come off the wire as Python ints; BigInt keeps them exact past 2^53.
  input_tokens = 0n;
  output_tokens = 0n;
  cached_tokens = 0n;
  request_bytes = 0;
  response_bytes = 0;
  schema_bytes = 0;
  search_calls = 0;
  code_calls = 0;
  direct_calls = 0;
  code_tool_requests = 0;
  guidance_requests = 0;
  error: string | null = null;

  snapshot(): PyObj {
    return obj([
      ["requests", int(this.requests)], ["input_tokens", int(this.input_tokens)], ["output_tokens", int(this.output_tokens)],
      ["cached_tokens", int(this.cached_tokens)], ["request_bytes", int(this.request_bytes)],
      ["response_bytes", int(this.response_bytes)], ["schema_bytes", int(this.schema_bytes)],
      ["search_calls", int(this.search_calls)], ["code_calls", int(this.code_calls)], ["direct_calls", int(this.direct_calls)],
      ["code_tool_requests", int(this.code_tool_requests)], ["guidance_requests", int(this.guidance_requests)],
      ["error", this.error],
    ]);
  }

  private settled: Promise<void> = Promise.resolve();

  /** Reserves a paid call once every earlier one is accounted: an open call's spend is unknown, so two that overlap would
   *  both be admitted against the same remaining allowance. Disposing the answer lets the next call in. */
  async admit(size: number): Promise<Disposable & { granted: boolean }> {
    const earlier = this.settled;
    const { promise, resolve } = Promise.withResolvers<void>();
    this.settled = promise;
    await earlier;
    return { granted: this.reserve(size), [Symbol.dispose]: resolve };
  }

  reserve(size: number): boolean {
    if (this.error || this.requests >= MAX_REQUESTS || this.input_tokens >= BigInt(INPUT_BUDGET)
      || this.output_tokens >= BigInt(OUTPUT_BUDGET)) {
      return false;
    }
    this.requests += 1;
    this.request_bytes += size;
    return true;
  }

  recordShape(payload: PyValue): void {
    const declarations: PyValue[] = [...iter(get(payload, "tools", []))];
    for (const item of iter(get(payload, "input", []))) {
      if (isPyObj(item) && pyIn(get(item, "type"), ["additional_tools", "tool_search_output"])) {
        declarations.push(...iter(get(item, "tools", [])));
      }
    }
    this.schema_bytes += dumps(declarations, ",", ":").length;
    this.code_tool_requests += declaredTools(declarations).some((tool) => pyEq(get(tool, "name"), EXEC_TOOL)) ? 1 : 0;
    this.guidance_requests += dumps(payload).includes("<code_mode_orchestration>") ? 1 : 0;
  }

  recordItem(item: PyValue, index: PyValue, seen: Set<string>): void {
    const kind = get(item, "type");
    if (!pyIn(kind, ["tool_search_call", "custom_tool_call", "function_call"])) return;
    // Added/done/terminal representations of the same item count once. The
    // registry belongs to one response, not the entire multi-request probe.
    const keys = new Set<string>();
    for (const key of ["id", "call_id"]) {
      if (truthy(get(item, key))) keys.add(JSON.stringify([kind, key, hashKey(sub(item, key))]));
    }
    if (index !== null) keys.add(JSON.stringify([kind, "index", hashKey(index)]));
    const duplicate = [...keys].some((k) => seen.has(k));
    for (const k of keys) seen.add(k);
    if (duplicate) return;
    this.search_calls += kind === "tool_search_call" ? 1 : 0;
    this.code_calls += kind === "custom_tool_call" ? 1 : 0;
    this.direct_calls += kind === "function_call" ? 1 : 0;
  }

  finish(usage: PyValue, error: string | null = null): void {
    if (!isPyObj(usage) || ["input_tokens", "output_tokens"].some((key) => {
      const v = get(usage, key);
      return !isExactInt(v) || BigInt(v.__pyNum) < 0n;
    })) {
      this.error = error || "vendor response omitted usage; stopping rather than guessing spend";
      return;
    }
    const input = BigInt((sub(usage, "input_tokens") as { __pyNum: string }).__pyNum);
    this.input_tokens += input;
    this.output_tokens += BigInt((sub(usage, "output_tokens") as { __pyNum: string }).__pyNum);
    const details = get(usage, "input_tokens_details", obj([]));
    const cached = isPyObj(details) ? get(details, "cached_tokens", int(0)) : null;
    if (!isExactInt(cached as PyValue) || !(BigInt((cached as { __pyNum: string }).__pyNum) >= 0n
      && BigInt((cached as { __pyNum: string }).__pyNum) <= input)) {
      this.error = "vendor response contained invalid cache usage; stopping";
      return;
    }
    this.cached_tokens += BigInt((cached as { __pyNum: string }).__pyNum);
    this.error = error || this.error;
  }
}

/** The request-handler slice the proxy reads: http.server's, or a test's fake. */
export type ProxyRequest = Pick<Request, "path" | "headers" | "rfile" | "wfile" | "sendResponse" | "sendHeader" | "endHeaders" | "sendError"> & {
  closeConnection: boolean;
};

const bytesStrip = (b: Uint8Array): Uint8Array => {
  const ws = (c: number) => c === 0x20 || (c >= 0x09 && c <= 0x0d);
  let a = 0;
  let z = b.length;
  while (a < z && ws(b[a]!)) a++;
  while (z > a && ws(b[z - 1]!)) z--;
  return b.subarray(a, z);
};
const startsWith = (b: Uint8Array, prefix: string) =>
  b.length >= prefix.length && [...prefix].every((ch, i) => b[i] === ch.charCodeAt(0));

export function proxyHandler(budget: Budget): Methods & { GET(h: ProxyRequest): Promise<void>; POST(h: ProxyRequest): Promise<void> } {
  return {
    // Request and credential details must not enter logs: http.server's log_message is silenced,
    // and python-http never logs a request.
    async GET(h: ProxyRequest): Promise<void> {
      // Discovery must see the backend's tool_mode, not an eligibility override in the A/B config.
      if (/^\/models\?client_version=[\d.]+$/.test(h.path)) {
        const bearer = h.headers.get("Authorization", "") as string;
        const localBearer = process.env.SPLICE_PROBE_BEARER ?? "";
        if (!bearer.startsWith("Bearer ") || (localBearer && bearer === "Bearer " + localBearer)) {
          h.sendError(400, "invalid probe credential boundary");
          return;
        }
        if (!budget.reserve(0)) {
          h.sendError(429, "probe budget exhausted or halted");
          return;
        }
        const upstream = probeSeams.httpsConnection("chatgpt.com", 120);
        try {
          const headers: [string, string][] = [["Authorization", bearer]];
          const account = h.headers.get("ChatGPT-Account-Id");
          if (account) headers.push(["ChatGPT-Account-Id", account]);
          headers.push(["Accept-Encoding", "identity"]);
          upstream.request("GET", "/backend-api/codex" + h.path, new Uint8Array(0), headers);
          const response = await upstream.getresponse();
          const data = await response.read(MAX_BODY + 1);
          budget.response_bytes += data.length;
          if (data.length > MAX_BODY) throw new ValueError("oversized model list");
          if (response.status !== 200) budget.error = "vendor HTTP " + response.status;
          h.sendResponse(response.status);
          h.sendHeader("Content-Type", response.getheader("Content-Type", "application/json") as string);
          h.sendHeader("Content-Length", String(data.length));
          h.endHeaders();
          h.wfile.write(data);
        } catch (error) {
          if (!(isOSError(error) || isValueError(error) || isHTTPException(error))) throw error;
          budget.error = pyName(error);
          h.sendError(502, "model discovery failed");
        } finally {
          upstream.close();
        }
        return;
      }
      const payload = Buffer.from(dumps(budget.snapshot()), "utf8");
      h.sendResponse(h.path === "/metrics" ? 200 : 404);
      h.sendHeader("Content-Type", "application/json");
      h.sendHeader("Content-Length", String(payload.length));
      h.endHeaders();
      h.wfile.write(payload);
    },

    async POST(h: ProxyRequest): Promise<void> {
      const size = pyInt(h.headers.get("Content-Length", "0") as string);
      const bearer = h.headers.get("Authorization", "") as string;
      const localBearer = process.env.SPLICE_PROBE_BEARER ?? "";
      if (h.path !== "/responses" || !(0 < size && size <= MAX_BODY)
        || truthy(h.headers.get("Content-Encoding")) || !bearer.startsWith("Bearer ")
        || (localBearer && bearer === "Bearer " + localBearer)) {
        h.sendError(400, "invalid probe request or credential boundary");
        return;
      }
      const body = await h.rfile.read(size);
      let payload: PyValue;
      try {
        payload = loadsBytes(body);
        if (!isPyObj(payload) || !pyEq(get(payload, "model"), "gpt-6-astra")) {
          throw new ValueError("probe permits only the approved Astra model");
        }
        const reasoning = get(payload, "reasoning");
        if (!isPyObj(reasoning) || !pyEq(get(reasoning, "effort"), "high")) {
          throw new ValueError("probe permits only the approved high effort");
        }
      } catch (e) {
        if (!(isValueError(e) || isTypeError(e))) throw e;
        h.sendError(400, "invalid probe model or JSON");
        return;
      }
      using admission = await budget.admit(body.length);
      if (!admission.granted) {
        h.sendError(429, "probe budget exhausted or halted");
        return;
      }
      budget.recordShape(payload);
      const upstream: UpstreamConnection = probeSeams.httpsConnection("chatgpt.com", 120);
      let usage: PyValue = null;
      let error: string | null = null;
      let accounted = false;
      const seenItems = new Set<string>();
      try {
        const excluded = new Set(["host", "connection", "content-length", "transfer-encoding", "accept-encoding"]);
        const headers: [string, string][] = [];
        for (const [k, v] of h.headers.items()) {
          if (excluded.has(k.toLowerCase())) continue;
          const hit = headers.find(([name]) => name === k);
          if (hit) hit[1] = v;
          else headers.push([k, v]);
        }
        headers.push(["Accept-Encoding", "identity"]);
        upstream.request("POST", "/backend-api/codex/responses", body, headers);
        const response = await upstream.getresponse();
        if (response.status !== 200) error = `vendor HTTP ${response.status}`;
        h.sendResponse(response.status);
        h.sendHeader("Content-Type", response.getheader("Content-Type", "application/json") as string);
        h.sendHeader("Connection", "close");
        h.endHeaders();
        let pending: Uint8Array = new Uint8Array(0);
        let forwarding = true;
        for (;;) {
          const chunk = await response.read1(65536);
          if (chunk.length === 0) break;
          budget.response_bytes += chunk.length;
          pending = Buffer.concat([pending, chunk]);
          for (let nl = pending.indexOf(0x0a); nl >= 0; nl = pending.indexOf(0x0a)) {
            if (nl > MAX_BODY) throw new ValueError("oversized upstream frame");
            const line = pending.subarray(0, nl);
            pending = pending.subarray(nl + 1);
            if (!startsWith(line, "data: ") || Buffer.from(bytesStrip(line.subarray(6))).toString("latin1") === "[DONE]") continue;
            let event: PyValue;
            try {
              event = loadsBytes(line.subarray(6));
            } catch (e) {
              if (isValueError(e)) continue;
              throw e;
            }
            const type = get(event, "type");
            if (pyIn(type, ["response.output_item.added", "response.output_item.done"])) {
              budget.recordItem(get(event, "item", obj([])), get(event, "output_index"), seenItems);
            }
            if (pyIn(type, ["response.completed", "response.incomplete", "response.failed"])) {
              if (accounted) throw new ValueError("duplicate terminal response");
              const terminal = get(event, "response", obj([]));
              usage = get(terminal, "usage");
              iter(get(terminal, "output", [])).forEach((item, index) => budget.recordItem(item, int(index), seenItems));
              if (!pyEq(sub(event, "type"), "response.completed")) error = "vendor response did not complete";
              // A forwarded terminal can immediately trigger another vendor request.
              budget.finish(usage, error);
              accounted = true;
            }
          }
          if (pending.length > MAX_BODY) throw new ValueError("oversized upstream frame");
          if (forwarding) {
            try {
              h.wfile.write(chunk);
              h.wfile.flush();
            } catch (e) {
              if (!isOSError(e)) throw e;
              forwarding = false;
              error = "client disconnected; upstream drained for usage";
            }
          }
        }
      } catch (exc) {
        if (!(isOSError(exc) || isValueError(exc) || isHTTPException(exc))) throw exc;
        error = pyName(exc);
      } finally {
        h.closeConnection = true;
        upstream.close();
        if (!accounted) budget.finish(usage, error);
        else if (error) budget.error = error;
      }
    },
  };
}
