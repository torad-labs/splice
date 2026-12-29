// Launch a session with SPLICE_LABEL_REVIEW=<title>. See the queue in the console, the
// reviews command or the board tool; decide on a review with its session row's buttons.
import type { Handle, Json, ModSessionRow, Register, Theme, UiRenderAnswer } from "../../contract/index.ts";

interface Review {
  readonly id: string;
  readonly session: string;
  readonly title: string;
}

const MOD = "reviews";

function isReview(v: Json | undefined): v is Json & { id: string; session: string; title: string } {
  return typeof v === "object" && v !== null && !Array.isArray(v) &&
    typeof (v as { id?: unknown }).id === "string" &&
    typeof (v as { session?: unknown }).session === "string" &&
    typeof (v as { title?: unknown }).title === "string";
}

function row(r: Review): ModSessionRow {
  return {
    id: `${MOD}:${r.id}`,
    kind: "review",
    parent: r.session,
    title: r.title,
    status: "waiting",
    needs: { text: "Approve the change or say what to redo." },
    actions: [
      { label: "Approve", tool: "resolve", arguments: { review: r.id, verdict: "approved" }, confirm: true },
      {
        label: "Ask for changes",
        tool: "resolve",
        arguments: { review: r.id, verdict: "changes" },
        input: { name: "reason", label: "What should change?", multiline: true },
      },
    ],
    mod: MOD,
  };
}

function count(n: number) {
  return n === 1 ? "1 open review" : `${n} open reviews`;
}

// A stock MCP Apps host frames the same self-contained board as the console.
// No control-plane credentials or session data cross the frame bridge.
const connect = `<script>
  const send = message => parent.postMessage({ jsonrpc: "2.0", ...message }, "*");
  addEventListener("message", ({ source, data }) => {
    if (source !== parent || data?.jsonrpc !== "2.0") return;
    if (data.method === "ping") send({ id: data.id, result: {} });
    if (data.id !== 1 || !data.result) return;
    const theme = data.result.hostContext?.theme;
    if (theme === "dark" || theme === "light") document.documentElement.dataset.theme = theme;
    send({ method: "ui/notifications/initialized", params: {} });
    send({ method: "ui/notifications/size-changed", params: { height: document.body.offsetHeight } });
  });
  send({ id: 1, method: "ui/initialize", params: {
    protocolVersion: "2026-01-26", appInfo: { name: "reviews", version: "0.1.0" }, appCapabilities: {}
  } });
</script>`;

function page(reviews: readonly Review[], theme: Theme, board = false): UiRenderAnswer {
  const items = reviews.map(r => `<li>${r.title.replace(/[&<>"]/g, c => `&#${c.charCodeAt(0)};`)}</li>`).join("");
  const title = "Review queue";
  return {
    title,
    html: `<!doctype html><html lang="en" data-theme="${theme}"><head><meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1"><title>${title}</title>
      <style>
        :root{color-scheme:light;--ground:#fcfdfb;--ink-strong:#0b201f;--rule:#d6e2dd}
        [data-theme=dark]{color-scheme:dark;--ground:#080f0f;--ink-strong:#f1f7f5;--rule:#293c39}
        body{margin:0;padding:1rem;background:var(--ground);color:var(--ink-strong);overflow-wrap:anywhere;
             font:600 .875rem/1.25rem Torad,system-ui,sans-serif}
        h1{margin:0;font-size:1.375rem;line-height:1.75rem;font-weight:600}
        ul{list-style:none;padding:0;margin:.5rem 0 0}li{padding:.75rem 0}li+li{border-top:1px solid var(--rule)}
      </style></head><body><main><h1>${count(reviews.length)}</h1>${items ? `<ul>${items}</ul>` : ""}</main>
      ${board ? connect : ""}</body></html>`,
  };
}

async function open(store: Handle["store"]) {
  const reviews: Review[] = [];
  for (const key of await store.list("review/")) {
    const v = await store.get(key);
    if (isReview(v)) reviews.push(v);
  }
  return reviews;
}

export const register: Register<"serve"> = (on) => {

  // A lifecycle hook: a session launched with SPLICE_LABEL_REVIEW=<title> opens a review under it.
  on("session.start", async ($, e, next) => {
    const title = e.labels["review"];
    if (title && !e.seenBefore) {
      await $.store.set(`review/${e.session}`, { id: e.session, session: e.session, title });
      $.sessions.invalidate();
    }
    return next(e);
  });

  // Rows: the onion adds this mod's rows to what the rest of the chain answers.
  on("sessions.list", async ($, e, next) => {
    const rows = await next(e);
    if (!e.allRows) return rows;
    return [...rows, ...(await open($.store)).map(row)];
  }).catch(async ($, e, next) => {
    $.log(`sessions.list: ${e.error.message}`);
    return next(e);
  });

  // The tool behind the row's buttons. It is marked for the app alone, so the model never sees it.
  on("tool.call", { server: MOD, tool: "resolve" }, async ($, e, next) => {
    if (e.caller !== "app") return next(e);
    const { review, verdict } = e.arguments;
    if (typeof review !== "string" || (verdict !== "approved" && verdict !== "changes")) {
      throw new Error("Choose a review and a verdict.");
    }
    const given = e.arguments["reason"];
    const reason = typeof given === "string" ? given.trim() : "";
    if (verdict === "changes" && !reason) throw new Error("Say what should change; the review stays open.");
    if (!isReview(await $.store.get(`review/${review}`))) throw new Error("This review is no longer open.");
    await $.store.delete(`review/${review}`);
    $.sessions.invalidate();
    const why = reason ? `: ${reason}` : "";
    return { content: [{ type: "text", text: `Review ${review} closed as ${verdict}${why}.` }] };
  });

  // A tool the model calls, answering in words and a declared view.
  on("tool.call", { server: MOD, tool: "board" }, async ($) => {
    const reviews = await open($.store);
    return $.ui.respond({ text: count(reviews.length) + ".", ui: "ui://reviews/board" });
  });

  on("command.run", { command: "reviews" }, async ($, e) => {
    const query = e.args.trim().toLowerCase();
    const reviews = (await open($.store)).filter(r => r.title.toLowerCase().includes(query));
    return { text: [count(reviews.length), ...reviews.map(r => r.title)].join("\n") };
  });

  on("ui.render", { slot: "page", page: "queue" }, async ($, e) => page(await open($.store), e.theme));
  on("ui.render", { slot: "view" }, async ($, e) => page(await open($.store), e.theme, true));
  on("ui.render", { slot: "row" }, async ($, e, next) => {
    if (e.slot.kind !== "row") return next(e);
    const review = await $.store.get(`review/${e.slot.row.slice(MOD.length + 1)}`);
    if (!isReview(review)) throw new Error("This review is no longer open.");
    return page([review], e.theme);
  });
};
