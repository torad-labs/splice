// Private AT-SPI tree and virtual GLib clock for the command tests. No GI, display, device or bus.
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { basename, join } from "node:path";
import { runInNewContext } from "node:vm";
import * as audit from "../log.js";

const [, , , modulePath, ...ARGV] = process.argv;
const file = join(process.env.HOME, "screen.json");
const screen = JSON.parse(readFileSync(file, "utf8"));
if (screen.noisy && basename(modulePath) === "composer.js") {
  writeFileSync(2, "(gjs:1): accessibility diagnostic\n".repeat(70_000));
}
const save = () => writeFileSync(file, JSON.stringify(screen));
function unsafe(action) {
  appendFileSync(join(process.env.HOME, "unsafe"), action + "\n");
  screen.focus = "Desktop";
  save();
  throw Error(action);
}
if (modulePath === "link.sh") {
  const uri = ARGV.at(-1).replace("claude://claude.ai/", "app://localhost/");
  // A cold project link opens the list, not the requested thread.
  if (screen.uri) (screen.drafts ??= {})[screen.uri] = screen.draft;
  screen.uri = uri.split("?")[0];
  screen.thread = uri;
  screen.draft = screen.drafts?.[uri] ?? "";
  save();
  process.exit(0);
}
if (modulePath === "clipboard.js") {
  if (ARGV.includes("TARGETS")) console.log("UTF8_STRING");
  else if (ARGV.includes("-out")) process.stdout.write(screen.clipboard ?? "");
  else { screen.clipboard = await Bun.stdin.text(); save(); }
  process.exit(0);
}
if (basename(modulePath) === "remote-keyboard.js" && screen.restore === "failed") {
  // A loan on this desktop would leave the wrong window active and the next Enter would submit there.
  screen.focus = "Desktop";
  enter();
  process.exit(1);
}
if (basename(modulePath) !== "composer.js") unsafe(basename(modulePath));
const input = await Bun.stdin.text();
const { at, log, act } = JSON.parse(input);
const window = ["own", "now"].includes(ARGV[5]);
let uri = screen.uri ?? (screen.page === "target" ? (window ? "app://localhost/cowork/" + ARGV[1] : at) : "app://localhost/cowork/other");
const answer = () => appendFileSync(log.path, JSON.stringify({ type: "system", subtype: "permission_response", uuid: "q" }) + "\n");
const node = (role, name, children = [], attributes = {}) => ({
  get_name: () => name, get_role_name: () => role, get_role: () => role,
  get_child_count: () => children.length, get_child_at_index: i => children[i],
  get_attributes: () => attributes, get_document_iface: () => ({ get_document_attribute_value: () => uri }),
  get_state_set: () => ({ contains: flag => ["SHOWING", "ENABLED"].includes(flag) }),
  grab_focus: () => unsafe("grab_focus"),
  do_action: () => unsafe("unexpected action " + name),
});
function enter() {
  if (screen.focus === "editor") screen.editor = "Enter";
  else screen.submitted = screen.draft;
  save();
}
const wake = ARGV[5] === "wake" || ARGV[5] === "guarded";
const paragraphs = wake || window ? screen.draft.split("\n").map(line => node("paragraph", line)) : [];
const context = {
  get_n_actions: () => 1, get_action_name: () => "showContextMenu",
  do_action() {
    const item = screen.reference ? (screen.selected ? copy : select) : paste;
    page.children.push(item);
    return true;
  },
};
const document = { get_parent: () => context, get_role_name: () => "document web", grab_focus: () => true };
const select = {
  ...node("MENU_ITEM", "Select All"),
  do_action() { screen.selected = true; page.children.pop(); return true; },
};
const copy = {
  ...node("MENU_ITEM", "Copy"),
  do_action() {
    screen.clipboard = screen.reference;
    screen.selected = false;
    page.children.pop();
    save();
    return true;
  },
};
const paste = {
  ...node("MENU_ITEM", "Paste"),
  do_action() {
    screen.draft += screen.clipboard;
    if (inThread && act?.card && screen.draft.endsWith("\nCard: " + act.card)) {
      const address = (screen.parent ?? uri.split("?thread=")[1]) + "/" + act.card;
      screen.reference = screen.draft.slice(0, -act.card.length) + "@" + address + " ";
      screen.draft = screen.draft.slice(0, -act.card.length) + "\ufffc ";
    }
    paragraphs.splice(0, paragraphs.length, ...screen.draft.split("\n").map(line => node("paragraph", line)));
    save();
    if (screen.interrupt === "enter") send.do_action();
    if (screen.interrupt === "guard") process.exit(75);
    if (screen.interrupt === "next-draft") {
      send.do_action();
      screen.draft = "next draft";
      save();
      process.exit(75);
    }
    return true;
  },
};
const entry = {
  ...node("entry", "", paragraphs, { class: "ProseMirror" }),
  ...context,
  get_parent: () => document,
  grab_focus: () => window || unsafe("grab_focus"),
  get_state_set: () => ({ contains: flag => flag === "SHOWING" || (flag === "FOCUSED" && screen.focused) }),
  get_editable_text_iface: () => !screen.editable ? null : {
    insert_text(offset, text, bytes) {
      if (offset !== 0 || bytes !== Buffer.byteLength(text)) throw Error("invalid insertion");
      if (screen.inserted) unsafe("repeated insertion");
      screen.inserted = text;
      screen.draft = text + screen.draft;
      if (screen.interrupt === "timeout") screen.draft = "later edit";
      if (screen.interrupt === "enter") screen.draft = "";
      enter();
      return true;
    },
  },
};
const inThread = screen.thread?.includes("?thread=");
const send = {
  ...node("PUSH_BUTTON", inThread ? "Send" : "Send message"),
  get_state_set: () => ({ contains: flag => flag === "SHOWING" || (flag === "ENABLED" && !!screen.draft) }),
  do_action() {
    screen.submitted = screen.reference ? screen.reference.replace("\nCard: @", "\nCard: ").trimEnd() : screen.draft;
    delete screen.reference;
    (screen.messages ??= []).push(screen.submitted);
    screen.draft = "";
    paragraphs.length = 0;
    save();
    if (act?.request) answer();
    else {
      const sent = { type: "user", message: { content: screen.submitted }, uuid: "reply" };
      const started = { type: "command_lifecycle", state: "started", command_uuid: sent.uuid };
      appendFileSync(log.path, JSON.stringify(sent) + "\n" + JSON.stringify(started) + "\n");
    }
    return true;
  },
};
const choices = (screen.labels ?? ["A", "B"]).map(label => ({
  ...node("toggle button", label, [], { class: "cds-question-row" }),
  do_action() {
    screen.choice = label;
    (screen.messages ??= []).push(label);
    enter();
    if (act.kind === "card") {
      const chosen = { type: "user", message: { content: 'Chose "' + (screen.logged ?? label) + '"' } };
      appendFileSync(log.path, JSON.stringify(chosen) + "\n");
    } else answer();
    return true;
  },
}));
const question = node("PANEL", "Which? Choose one of 2 options.", choices);
const thread = {
  ...node("link", "Private thread"),
  get_hyperlink: () => ({ get_uri: () => screen.thread }),
  do_action() { screen.uri = uri = screen.thread; save(); changed({ source: app }); return true; },
};
const card = node("PANEL", "Choose", choices, { id: "decision-cmsg_1234" });
// A project has two reply boxes under the same document. The first one belongs to the
// main chat, even when the thread has focus. The thread has a separately named Send.
const feed = { ...node("panel", "Thread messages"), get_parent: () => tab };
const tab = node("scroll pane", "", [feed, entry, send], { "xml-roles": "tabpanel" });
const project = [thread, node("entry", "", [], { class: "ProseMirror" }), node("PUSH_BUTTON", "Send"), tab];
const children = act?.kind === "card" && !uri.includes("/cowork/") ? [thread, card] :
  inThread ? project : wake ? [entry, send] : [entry, send, question];
if (act?.kind === "stop") children.push({
  ...node("PUSH_BUTTON", "Stop response"),
  do_action() {
    if (uri !== at) unsafe("stopped the wrong chat");
    (screen.stopped ??= []).push(act.turn);
    save();
    appendFileSync(log.path, JSON.stringify({ type: "command_lifecycle", command_uuid: act.turn, state: "cancelled" }) + "\n");
    return true;
  },
});
const page = { ...node("document web", "", children), children };
const app = { ...node("application", "", [page]), get_process_id: () => Number(ARGV[0]) };
const flags = new Proxy({}, { get: (_, property) => property });
let changed;
const A = {
  init() {}, get_desktop: () => node("desktop", "", [app]), StateType: flags, Role: flags,
  Text: class { get_text() { return this === entry ? screen.draft : paragraphs.includes(this) ? this.get_name() : ""; } },
  ScrollType: flags,
  EventListener: { new: listener => ({ register() { changed = listener; }, deregister() {} }) },
};

let now = 1, timer = 0;
const tasks = new Map();
function schedule(ms, run) { tasks.set(++timer, { time: now + ms, run }); return timer; }
const GLib = {
  MainLoop: class {
    quit() { this.done = true; }
    run() {
      while (!this.done) {
        const [id, task] = [...tasks].sort((a, b) => a[1].time - b[1].time)[0];
        tasks.delete(id);
        now = task.time;
        task.run();
      }
    }
  },
  timeout_add: (_, ms, run) => schedule(ms, run), idle_add: (_, run) => schedule(0, run),
  source_remove: id => tasks.delete(id), getenv: key => process.env[key], SpawnFlags: {},
  spawn_sync: () => wake || window ? [true, Buffer.from(String(screen.idle ?? 360000)), null, 0] : unsafe("seat idle"),
};
const Gio = {
  File: { new_for_path: () => ({ read: () => ({ data: readFileSync(log.path), seek(n) { this.data = this.data.subarray(n); } }) }) },
  MemoryOutputStream: { new_resizable: () => ({
    splice(source) { this.data = source.data; }, steal_as_bytes() { return { get_data: () => this.data }; },
  }) },
  OutputStreamSpliceFlags: {},
};
GLib.SeekType = {};
const GioUnix = { InputStream: class { data = Buffer.from(input); } };
// Supply only GJS's platform imports; execute the actual composer and log functions.
const code = readFileSync(modulePath, "utf8").replace(/^import .*;$/gm, "");
runInNewContext(code, {
  ...audit, A, GLib, Gio, GioUnix, ARGV, Date: { now: () => now }, System: { exit: process.exit },
  TextEncoder, TextDecoder, print: console.log, printerr: console.error,
});
