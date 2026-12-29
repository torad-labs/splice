// The reply view's connector for splice's own pages: it reads one session from the splice that served the page and hands
// a view what it reads, drawing nothing itself. A host that relays the transcript and the feed through its own channel
// does not need this file; it feeds the view (reply-view.js) itself.
//
//   import { connect } from "/reply-view/connect.js";
//   const conn = connect(view, { session, onLocked, onEarlier, onState });   // view: anything with addHistory and addLive
//   await conn.earlier();                                           // the page before the oldest one handed on
//   conn.close();                                                   // stops every read
//
// History: GET /api/sessions/{id}/transcript?before=end first, then cursor=after:<highest index handed on> soon after
// each turn starts or ends and each hello (and every 5 s while the feed is not connected). The feed:
// GET /api/sessions/{id}/live read with fetch and a stream reader, because an EventSource cannot send the key in a
// header and the key never goes in an address. The key is the console key this browser holds (console/api.js).

const KEY_STORE = "splice-console-access-key";
/** The console key this browser holds, or "" when it holds none or will not say. */
export function accessKey() {
  try {
    return localStorage.getItem(KEY_STORE) || "";
  } catch (err) {
    console.warn("[reply-view] read access key from localStorage failed", err);
    return "";
  }
}
/** After a turn starts or ends, the transcript read waits this long, so what the turn waited on or wrote is there. */
const SOON_MS = 300;
/** How often history is read while no feed is connected. */
const POLL_MS = 5_000;
/** A feed that dropped is joined again after this, doubling while joins keep failing, up to FEED_MAX_MS. */
const FEED_FIRST_MS = 1_000;
const FEED_MAX_MS = 30_000;
/** A splice that refuses the feed (a 404, a 5xx) is asked again after this. */
const FEED_REFUSED_MS = 30_000;

export function connect(view, { session, onLocked, onEarlier, onState } = {}) {
  const base = `/api/sessions/${encodeURIComponent(session)}`;
  const aborts = new Set();
  const timers = new Set();
  /** What was handed on, by index, as it was sent: an `after:` read sends the last message again, unchanged or grown. */
  const handed = new Map();
  let closed = false;
  let locked = false;
  /** What splice last answered of the transcript, told to the host when it changes: "read" (a page of it), "off"
   *  (reading conversations is turned off), "gone" (it holds no transcript for the session) or "failed". */
  let state = null;
  const tell = (now, detail = "") => {
    if (now === state || closed || locked) return;
    state = now;
    if (onState) onState(now, detail);
  };
  let earliest = null; // the cursor of the page before the oldest one handed on, or null when none is older
  let highest = -1;
  let feedOpen = false;
  let feedDelay = FEED_FIRST_MS;
  let turn = Promise.resolve(); // the last history read asked for, which the next one waits on
  let waiting = false; // a read of what is new is asked for and has not started
  let pollTimer = null;
  let soonTimer = null;

  const later = (ms, fn) => {
    const t = setTimeout(() => {
      timers.delete(t);
      if (!closed && !locked) fn();
    }, ms);
    timers.add(t);
    return t;
  };
  const drop = (t) => {
    if (t === null) return;
    clearTimeout(t);
    timers.delete(t);
  };

  const lock = () => {
    if (locked || closed) return;
    locked = true;
    stopAll();
    if (onLocked) onLocked();
  };

  const stopAll = () => {
    for (const a of aborts) a.abort();
    aborts.clear();
    for (const t of timers) clearTimeout(t);
    timers.clear();
    pollTimer = null;
    soonTimer = null;
  };

  /** One request with the key; a 401 locks the connector. Resolves to the response, or null when it was refused. The
   *  caller drops [abort] once it has read the body, so closing stops a body still on its way. */
  const get = async (path, accept, abort) => {
    aborts.add(abort);
    const headers = { Accept: accept };
    const k = accessKey();
    if (k) headers.Authorization = `Bearer ${k}`;
    const res = await fetch(path, { headers, signal: abort.signal, cache: "no-store" });
    if (res.status === 401) {
      lock();
      return null;
    }
    return res;
  };
  const aborted = (err) => err instanceof DOMException && err.name === "AbortError";

  /** Hand the view the messages it has not been handed as they are now. */
  const hand = (messages) => {
    if (closed || locked || !Array.isArray(messages)) return;
    const fresh = [];
    for (const m of messages) {
      if (!m || typeof m.index !== "number") continue;
      const sent = JSON.stringify(m);
      if (handed.get(m.index) === sent) continue;
      handed.set(m.index, sent);
      if (m.index > highest) highest = m.index;
      fresh.push(m);
    }
    if (fresh.length) view.addHistory(fresh);
  };

  const transcript = async (query) => {
    const abort = new AbortController();
    try {
      return await page(query, abort);
    } finally {
      aborts.delete(abort);
    }
  };
  const page = async (query, abort) => {
    let res;
    try {
      res = await get(`${base}/transcript?${query}`, "application/json", abort);
    } catch (err) {
      if (!aborted(err)) console.warn("[reply-view] transcript request failed", err);
      tell("failed");
      return null;
    }
    if (!res) return null;
    if (!res.ok) {
      // splice's own words for the refusal go to the host with the state, which decides where they are said
      let said = "";
      try {
        const body = await res.json();
        if (body && typeof body.error === "string") said = body.error;
      } catch (err) {
        if (!(err instanceof SyntaxError) && !aborted(err)) {
          console.warn("[reply-view] failed reading refusal body", err);
        }
      }
      tell(res.status === 404 ? "gone" : "failed", said);
      return null;
    }
    try {
      const body = await res.json();
      if (body && body.state === "off") {
        tell("off");
        return null;
      }
      tell("read");
      return body;
    } catch (err) {
      if (!aborted(err)) console.warn("[reply-view] transcript response JSON parse failed", err);
      tell("failed");
      return null;
    }
  };

  const tellEarlier = () => {
    if (onEarlier && !closed && !locked) onEarlier(earliest !== null);
  };

  /** The newest page, as a session opens: the page before it is remembered for earlier(). */
  const newest = async () => {
    const page = await transcript("before=end");
    if (!page || closed || locked) return;
    hand(page.messages);
    earliest = typeof page.earlier === "string" && page.earlier ? page.earlier : null;
    tellEarlier();
  };

  /** What follows the highest index handed on, page after page until none is left, so nothing between is skipped. */
  const follow = async () => {
    if (highest < 0) return newest();
    for (;;) {
      const from = highest;
      const page = await transcript(`cursor=${encodeURIComponent(`after:${from}`)}`);
      if (!page || closed || locked) return;
      hand(page.messages);
      if (page.more !== true) return;
      // a record too long for one page is all the page holds: the newest page is read, and the ones before it from there
      if (highest === from) return newest();
    }
  };

  /** Reads never overlap: each one waits for those asked for before it. */
  const inTurn = (what) => {
    const run = turn.then(() => (closed || locked ? undefined : what()));
    turn = run.catch((err) => console.warn("[reply-view] history read failed", err));
    return run;
  };
  /** Reads what is new; asked for again before it starts, it is still one read. */
  const read = (what) => {
    if (closed || locked || waiting) return;
    waiting = true;
    inTurn(() => {
      waiting = false;
      return what();
    });
  };

  const readSoon = () => {
    drop(soonTimer);
    soonTimer = later(SOON_MS, () => {
      soonTimer = null;
      read(follow);
    });
  };

  const poll = () => {
    drop(pollTimer);
    pollTimer = null;
    if (feedOpen) return;
    pollTimer = later(POLL_MS, () => {
      pollTimer = null;
      read(follow);
      poll();
    });
  };

  /** One SSE block ("event: x\ndata: {...}"), handed on when it parses; comments and anything unparseable are dropped. */
  const block = (lines) => {
    let event = "message";
    const data = [];
    for (const line of lines) {
      if (line === "" || line.startsWith(":")) continue;
      const colon = line.indexOf(":");
      const field = colon < 0 ? line : line.slice(0, colon);
      let value = colon < 0 ? "" : line.slice(colon + 1);
      if (value.startsWith(" ")) value = value.slice(1);
      if (field === "event") event = value;
      else if (field === "data") data.push(value);
    }
    if (!data.length) return;
    let parsed;
    try {
      parsed = JSON.parse(data.join("\n"));
    } catch (err) {
      if (err instanceof SyntaxError) return;
      throw err;
    }
    if (closed || locked) return;
    view.addLive({ event, data: parsed });
    if (event === "turn" || event === "end" || event === "hello") readSoon();
  };

  const feed = async () => {
    if (closed || locked) return;
    let opened = false;
    const abort = new AbortController();
    try {
      const res = await get(`${base}/live`, "text/event-stream", abort);
      if (!res) return;
      if (!res.ok || !res.body) {
        // not a lock: this splice serves no feed now. History is polled, and the feed is asked again later.
        aborts.delete(abort);
        poll();
        later(FEED_REFUSED_MS, feed);
        return;
      }
      opened = true;
      feedOpen = true;
      feedDelay = FEED_FIRST_MS;
      drop(pollTimer);
      pollTimer = null;
      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      let buffer = "";
      let lines = [];
      let done = false;
      while (!done) {
        const next = await reader.read();
        done = next.done;
        if (!done) buffer += decoder.decode(next.value, { stream: true });
        // a line ends at CRLF, LF or CR; a CR at the very end may be half of a CRLF still on its way, until the feed ends
        const ends = done ? /\r\n|\n|\r/ : /\r\n|\n|\r(?!$)/;
        let at;
        while ((at = buffer.search(ends)) >= 0) {
          const line = buffer.slice(0, at);
          buffer = buffer.slice(at + (buffer.startsWith("\r\n", at) ? 2 : 1));
          if (line === "") {
            block(lines);
            lines = [];
          } else {
            lines.push(line);
          }
          if (closed || locked) return;
        }
      }
    } catch (err) {
      if (!aborted(err)) console.warn("[reply-view] live SSE stream disconnected", err);
    }
    aborts.delete(abort);
    if (closed || locked) return;
    feedOpen = false;
    poll();
    const wait = opened ? FEED_FIRST_MS : feedDelay;
    feedDelay = opened ? FEED_FIRST_MS * 2 : Math.min(feedDelay * 2, FEED_MAX_MS);
    later(wait, feed);
  };

  read(newest);
  feed();

  return {
    /** Read the page before the oldest one handed on, hand it on, and say whether older ones remain. */
    earlier() {
      return inTurn(async () => {
        if (earliest === null) return;
        const page = await transcript(`before=${encodeURIComponent(earliest)}`);
        if (!page || closed || locked) return;
        hand(page.messages);
        earliest = typeof page.earlier === "string" && page.earlier ? page.earlier : null;
        tellEarlier();
      });
    },
    close() {
      closed = true;
      stopAll();
    },
  };
}
