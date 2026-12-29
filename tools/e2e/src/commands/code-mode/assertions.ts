import { dumps, loadsBytes, obj, type PyObj, type PyValue } from "../../compat/python-json.ts";
import { type Methods, type Request } from "../../compat/python-http.ts";
import {
  at, get, isKeyError, isTypeError, isValueError, iter, pyEq, pyIn, pyInt, StopIteration, sub, ValueError,
} from "../../compat/python-values.ts";
import { GUIDANCE } from "../code-mode-guidance.ts";
import { MAX_BODY, EXEC_TOOL, declaredTools, execNamespaced, int } from "./protocol.ts";
import { COMPLETION, PROBE_CASES } from "./probe.ts";

// =============================================================================================
// MOCK — the packaged bridge against an isolated daemon and a loopback upstream.
// =============================================================================================

export const SCRIPTS: Record<string, string> = {
  "lookup-edit": 'const data = JSON.parse(await tools.Read({file_path:"settings.json"})); ' +
    'data.timeout = 20; await tools.Write({file_path:"settings.json", content:JSON.stringify(data)}); ' +
    'text("UPDATED");',
  "independent-reads": 'const values = await Promise.all(["a.txt","b.txt","c.txt"].map(' +
    "file_path => tools.Read({file_path}))); text(values.reduce((s,v)=>s+Number(v),0));",
  "optional-discovery": 'text(await tools.mcp__release__lookup({}));',
  "background-result": 'text(await tools.Agent({prompt:"7 times 8"}));',
};
export const EXPECTED: Record<string, string> = {
  "lookup-edit": "UPDATED", "independent-reads": "110", "optional-discovery": "0.4.0", "background-result": "56",
};
export const EXPECTED_ROUNDS: Record<string, number> = {
  ...Object.fromEntries(PROBE_CASES.map(([c]) => [c, 2])),
  "toggle-probe": 4,
};
export const PREFACE = "Checking the current settings before updating them.";
export const CALLER_SYSTEM = "Use tools to verify the requested facts. Keep the final answer concise. " +
  "If a script tool is available, it may batch related tool operations. " +
  "Only synthetic tools exist; do not invent results or poll background jobs.";
export const TOGGLE_SYSTEM = "Toggle probe caller instructions.";
export const TOGGLE_PROMPT = "TOGGLE_GUIDANCE_PROBE";
export const TOGGLE_RESPONSE = "TOGGLE_OK";

const countOf = (hay: string, needle: string) => hay.split(needle).length - 1;

export function assertGuidance(body: PyValue, callerSystem: string, enabled: boolean): void {
  const inputItems = get(body, "input");
  if (!Array.isArray(inputItems) || inputItems.length < 2) {
    throw new ValueError("Responses lite input omitted its developer instruction");
  }
  if (!pyEq(get(inputItems[0] as PyValue, "type"), "additional_tools") || !pyEq(get(inputItems[0] as PyValue, "role"), "developer")) {
    throw new ValueError("missing Responses lite additional_tools prefix");
  }
  const expected = callerSystem + (enabled ? "\n\n" + GUIDANCE : "");
  // input[1] carries the caller's instructions and the guidance. A later developer item is a head prompt layer, such as
  // the standing prompt a head with no prompt of its own ships with (a493ed3e5); it never carries either of them.
  const layers = inputItems.slice(2).filter((item) => pyEq(get(item, "role"), "developer") && !pyEq(get(item, "type"), "additional_tools"));
  if (!pyEq(get(inputItems[1] as PyValue, "role"), "developer") || layers.some((layer) => {
    const text = get(layer, "content");
    return typeof text !== "string" || text === expected || text.includes(callerSystem) || text.includes("<code_mode_orchestration>");
  })) {
    throw new ValueError("developer instructions moved or duplicated");
  }
  const instructions = get(inputItems[1] as PyValue, "content");
  if (instructions !== expected) {
    throw new ValueError("developer instructions did not preserve the expected caller/guidance boundary");
  }
  if (countOf(instructions, "<code_mode_orchestration>") !== Number(enabled)) {
    throw new ValueError("code-mode guidance section count was not exactly one when enabled");
  }
  const declarations = declaredTools(get(inputItems[0] as PyValue, "tools", []));
  const runners = declarations.filter((tool) => pyEq(get(tool, "name"), EXEC_TOOL));
  if (runners.length !== Number(enabled) || runners.some((tool) => !pyEq(get(tool, "type"), "custom"))) {
    throw new ValueError("code-mode runner and guidance were not coupled");
  }
}

/** The mock upstream's shared state: per-case round counters, the toggle expectations, and the first
 *  protocol assertion that failed. */
export type MockState = Map<string, unknown>;
export const counter = (state: MockState, k: string) => (state.get(k) as number | undefined) ?? 0;

function message(id: string, text: string): PyObj {
  return obj([["type", "message"], ["id", id], ["role", "assistant"], ["status", "completed"],
    ["content", [obj([["type", "output_text"], ["text", text], ["annotations", []]])]]]);
}

export function mockHandler(state: MockState): Methods {
  return {
    GET(h: Request): void {
      if (!/^\/models\?client_version=[\d.]+$/.test(h.path)) {
        h.sendError(404, "unexpected mock route");
        return;
      }
      const data = Buffer.from(JSON.stringify({
        models: [{ slug: "gpt-6-astra", display_name: "Astra (mock)", context_window: 400000,
          tool_mode: "code_mode_only", use_responses_lite: true }],
      }), "utf8");
      h.sendResponse(200);
      h.sendHeader("Content-Type", "application/json");
      h.sendHeader("Content-Length", String(data.length));
      h.endHeaders();
      h.wfile.write(data);
    },
    async POST(h: Request): Promise<void> {
      try {
        const size = pyInt(h.headers.get("Content-Length", "0") as string);
        if (h.path !== "/responses" || !(0 < size && size <= MAX_BODY)) throw new ValueError("unexpected mock request");
        const body = loadsBytes(await h.rfile.read(size));
        const wire = dumps(body);
        let caseName: string;
        if (wire.includes("AUTH_PREFLIGHT")) caseName = "auth-preflight";
        else if (wire.includes(TOGGLE_PROMPT)) caseName = "toggle-probe";
        else {
          const hit = PROBE_CASES.find(([, prompt]) => wire.includes(prompt));
          if (hit === undefined) throw new StopIteration("");
          caseName = hit[0];
        }
        const account = caseName === "auth-preflight" ? "baseline" : "code_mode";
        if (h.headers.get("ChatGPT-Account-Id") !== account
          || !(h.headers.get("Authorization", "") as string).endsWith(".synthetic-" + account)) {
          throw new ValueError("wrong per-provider synthetic credentials");
        }
        state.set(caseName, counter(state, caseName) + 1);
        if (counter(state, caseName) > (EXPECTED_ROUNDS[caseName] ?? 1)) throw new ValueError("extra backend round");
        const input = sub(body, "input");
        const output = iter(input).filter((item) => pyEq(get(item, "type"), "custom_tool_call_output"));
        // .get("tools", []) alone: the iteration that can raise TypeError happens at each any(),
        // after assert_guidance, so it must not be hoisted here.
        const declaredValue = get(at(input, 0), "tools", []);
        const declared = () => declaredTools(declaredValue);
        let item: PyObj;
        if (caseName === "auth-preflight") item = message("auth-ok", "AUTH_OK");
        else if (caseName === "toggle-probe") {
          if (!state.has("toggle_enabled")) throw new ValueError("toggle probe arrived without an expected TOML state");
          assertGuidance(body, TOGGLE_SYSTEM, state.get("toggle_enabled") as boolean);
          if (!state.has("toggle_seen")) state.set("toggle_seen", []);
          (state.get("toggle_seen") as boolean[]).push(state.get("toggle_enabled") as boolean);
          item = message("toggle-ok", TOGGLE_RESPONSE);
        } else {
          assertGuidance(body, CALLER_SYSTEM, true);
          if (output.length === 0) {
            if (caseName === "optional-discovery") {
              // codex's code_mode_only surface (V4-388): no tool_search beside exec; a deferred tool is
              // named by the manual's deferred note and reached through ALL_TOOLS and tools.<Name>.
              const manual = String(get(declared().find((t) => pyEq(get(t, "name"), EXEC_TOOL)) ?? obj([]), "description", ""));
              if (declared().some((t) => pyEq(get(t, "type"), "tool_search"))) throw new ValueError("tool_search rode beside exec");
              if (manual.includes("### `mcp__release__lookup`") || !manual.includes("Some deferred nested tools may be omitted")) {
                throw new ValueError("release lookup was not deferred");
              }
            }
            item = obj([["type", "custom_tool_call"], ["id", "item-" + caseName], ["call_id", "outer-" + caseName],
              ...(execNamespaced(declaredValue) ? [["namespace", "functions"] as [string, PyValue]] : []),
              ["name", EXEC_TOOL], ["input", SCRIPTS[caseName] as string], ["status", "completed"]]);
          } else {
            const expected = EXPECTED[caseName] as string;
            // The background job's result reaches the model as the client's own completion message, not as a tool output.
            const proven = caseName === "background-result"
              ? iter(input).some((entry) => pyEq(get(entry, "role"), "user") && dumps(entry).includes(COMPLETION))
              : dumps(output).includes(expected);
            if (!proven) throw new ValueError("missing real synthetic tool evidence");
            if (iter(input).some((it) => pyEq(get(it, "type"), "function_call") || pyEq(get(it, "type"), "function_call_output"))) {
              throw new ValueError("owned client tool pairs leaked upstream");
            }
            if (caseName === "lookup-edit") {
              const entries = iter(input);
              const prefaces = entries.flatMap((entry, index) => (dumps(entry).includes(PREFACE) ? [index] : []));
              const outerIndex = entries.findIndex((entry) => pyEq(get(entry, "type"), "custom_tool_call"));
              if (outerIndex < 0) throw new StopIteration("");
              if (prefaces.length !== 1 || (prefaces[0] as number) >= outerIndex) {
                throw new ValueError("assistant continuity was lost, duplicated, or reordered");
              }
            }
            if (iter(input).some((it) => pyIn(get(it, "type"), ["tool_search_call", "tool_search_output"]))) {
              throw new ValueError("tool_search history rode beside exec");
            }
            item = message("final-" + caseName, expected);
          }
        }
        const items: PyObj[] = [item];
        if (caseName === "lookup-edit" && sub(item, "type") === "custom_tool_call") {
          // The client must replay emitted text while the same script awaits dependent calls.
          items.unshift(message("preface", PREFACE));
        }
        const response = obj([["id", "response-" + caseName], ["status", "completed"], ["output", items],
          ["usage", obj([["input_tokens", int(100)], ["output_tokens", int(10)],
            ["input_tokens_details", obj([["cached_tokens", int(0)]])]])]]);
        const events: PyValue[] = [obj([["type", "response.created"], ["response", obj([["id", sub(response, "id")], ["output", []]])]])];
        items.forEach((emitted, index) => {
          events.push(obj([["type", "response.output_item.added"], ["output_index", int(index)], ["item", emitted]]));
          if (sub(emitted, "type") === "message") {
            (sub(emitted, "content") as PyValue[]).forEach((part, contentIndex) => {
              events.push(obj([["type", "response.output_text.delta"], ["output_index", int(index)],
                ["content_index", int(contentIndex)], ["delta", sub(part, "text")]]));
            });
          }
          events.push(obj([["type", "response.output_item.done"], ["output_index", int(index)], ["item", emitted]]));
        });
        events.push(obj([["type", "response.completed"], ["response", response]]));
        const data = Buffer.from(events.map((event) => "data: " + dumps(event) + "\n\n").join(""), "utf8");
        h.sendResponse(200);
        h.sendHeader("Content-Type", "text/event-stream");
        h.sendHeader("Content-Length", String(data.length));
        h.endHeaders();
        h.wfile.write(data);
      } catch (error) {
        if (!(isValueError(error) || isKeyError(error) || isTypeError(error) || error instanceof StopIteration)) throw error;
        if (!state.has("error")) state.set("error", (error as Error).message);
        h.sendError(400, "mock protocol assertion failed");
      }
    },
  };
}
