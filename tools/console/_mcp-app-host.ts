// An MCP Apps host for the view tests: a page of its own origin that frames a shipped view in a sandbox, answers its
// hello, and hands it messages as a client does.
import type { Browser } from "@playwright/test";

export interface Message { jsonrpc?: string; id?: unknown; method?: string; params?: unknown; result?: unknown; error?: unknown }
interface HostWindow { said: Message[]; tell(message: Message): void }

/** What a host does beside answering ui/initialize. */
export interface HostScript {
  /** Sent once the view says hello, before its hello is answered. */
  readonly beforeHello?: readonly Message[];
  /** Sent once the view says it is ready. */
  readonly messages?: readonly Message[];
  /** What each request of the view gets, by method, one after the other. */
  readonly answers?: Readonly<Record<string, readonly Message[]>>;
}

/** Opens [view] in a fresh page and returns once it has taken in the script's messages. */
export async function openView(browser: Browser, view: string, script: HostScript = {}) {
  const page = await browser.newPage();
  // Give the host its own origin, as in an MCP Apps client. The sandboxed frame remains opaque.
  const host = "https://client.invalid/";
  await page.route(host, route => route.fulfill({ contentType: "text/html", body: "<!doctype html><body>" }));
  await page.goto(host);
  await page.evaluate(({ view, script }) => new Promise<void>((done) => {
    const here = window as unknown as HostWindow;
    const frame = document.createElement("iframe");
    frame.setAttribute("sandbox", "allow-scripts");
    const answers = new Map(Object.entries(script.answers ?? {}).map(([method, all]) => [method, [...all]]));
    here.said = [];
    here.tell = message => frame.contentWindow!.postMessage({ jsonrpc: "2.0", ...message }, "*");
    window.addEventListener("message", ({ source, data }) => {
      if (source !== frame.contentWindow) return;
      here.said.push(data);
      const answer = answers.get(data.method)?.shift();
      if (answer) here.tell({ id: data.id, ...answer });
      if (data.method === "ui/initialize") {
        script.beforeHello?.forEach(here.tell);
        here.tell({ id: data.id, result: { hostContext: {} } });
      }
      if (data.method === "ui/notifications/initialized") {
        script.messages?.forEach(here.tell);
        here.tell({ id: "settled", method: "ping" });
      }
      if (data.id === "settled") done();
    });
    frame.srcdoc = view;
    document.body.append(frame);
  }), { view, script });
  return {
    page,
    frame: page.frameLocator("iframe"),
    tell: (message: Message) => page.evaluate(m => (window as unknown as HostWindow).tell(m), message),
    said: () => page.evaluate(() => (window as unknown as HostWindow).said),
  };
}
