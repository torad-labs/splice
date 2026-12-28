// Run by gjs -m, not in Electron. Act only on the matching accessible document, never by screen position.
import A from "gi://Atspi?version=2.0";
import GLib from "gi://GLib";
import GioUnix from "gi://GioUnix";
import Gio from "gi://Gio";
import System from "system";
import { ink, openRequests, over, rowsOf } from "./log.js";

const [pid, session, action, id, since, pause] = ARGV;
// What this step is given on stdin. `text`: the words the box holds, or is to hold. `act`: what the request is tied to.
// `log`: the file and offset its later rows are read from. `at`: the address, where it isn't the chat's own.
const given = readInput();
const { text = "", over: draft, act, log, at = "app://localhost/cowork/" + session } = given;
/** The person's own words or press: it goes in while they use the computer, over a draft of theirs. */
const own = pause !== "wake";
/** The person said to send it whatever stands there. */
const atOnce = pause === "now";
const DRAFT = 16, INTERRUPTED = 75, HERE = 10, EDITED = 11, OVER = 13, NOT_SHOWN = 14, WAITS = 15;
const STEADY_MS = 700;
let outcome = 0;
A.init();
const desktop = A.get_desktop(0);
const state = (node, flag) => node.get_state_set().contains(flag);
const showing = node => state(node, A.StateType.SHOWING);
const enabled = node => state(node, A.StateType.ENABLED);
const nameOf = node => node.get_name() ?? "";
const documentUri = node => node.get_document_iface()?.get_document_attribute_value("URI");
const isButton = node => node.get_role() === A.Role.PUSH_BUTTON;
const textOf = node => A.Text.prototype.get_text.call(node, 0, -1);

function readInput() {
  const input = new GioUnix.InputStream({ fd: 0 });
  const all = Gio.MemoryOutputStream.new_resizable();
  all.splice(input, Gio.OutputStreamSpliceFlags.CLOSE_TARGET, null);
  return JSON.parse(new TextDecoder().decode(all.steal_as_bytes().get_data()) || "{}");
}

function children(node) {
  const nodes = [];
  for (let i = 0; i < node.get_child_count(); i++) {
    const child = node.get_child_at_index(i);
    if (child) nodes.push(child);
  }
  return nodes;
}

/** Whether a page is the one asked for. A project's page adds what else is open on it to its address. */
function isHere(uri) {
  if (uri === at) return true;
  const [path, thread] = at.split("?");
  if (!path.includes("/epitaxy/project/") || uri?.split("?")[0] !== path) return false;
  return !thread || uri.split(/[?&]/).includes(thread);
}

function find(node, matches) {
  if (matches(node)) return [node];
  if (node.get_role_name() === "document web" && documentUri(node)?.startsWith("app://localhost/") && !isHere(documentUri(node))) return [];
  return children(node).flatMap(child => find(child, matches));
}
const inPage = (app, matches) => find(app, node => matches(node) && showing(node) && isHere(documentUri(node)));

/** The reply box, and its Send, which stands there only once the box holds words while Claude responds. */
function composer(app) {
  const entries = inPage(app, node => node.get_role_name() === "entry" && node.get_attributes().class?.split(" ").includes("ProseMirror"));
  if (entries.length !== 1) return null;
  const send = inPage(app, node => isButton(node) && nameOf(node) === "Send message");
  return send.length > 1 ? null : { entry: entries[0], send: send[0] };
}

/** A line's words. A link stands as a node of its own, which the line's text only marks. */
function words(node) {
  const inside = children(node).filter(child => child.get_role_name() !== "static");
  return textOf(node).replace(/\ufffc/g, mark => inside.length ? words(inside.shift()) : mark);
}
/** The lines of the box that are laid out: all of them, or the last ones of long text. */
const lines = entry => children(entry).map(words).map(line => line === "\n" ? "" : line);
const isEmpty = entry => { const [first = "", ...more] = lines(entry); return !first && !more.length; };
/**
 * Whether the box holds `expected`. Desktop keeps some spaces and invisible characters its own way, so those aren't
 * compared. Of over 100 lines only the last ones are laid out, and each piece is checked as it goes in.
 */
function holds(entry, expected) {
  if (!expected) return isEmpty(entry);
  const seen = lines(entry), wanted = expected.split("\n").map(ink);
  return wanted.length > 100 && seen.length < wanted.length ? wanted.join("").endsWith(ink(seen.join(""))) && ink(seen.join("")) !== "" : ink(seen.join("")) === wanted.join("");
}

function click(node) {
  if (!enabled(node) || !node.do_action(0)) throw Error("Desktop did not accept the action");
}

function blurEntry(entry) {
  // Move focus off the ProseMirror editor so a stray Enter while Desktop is foregrounded cannot submit.
  let cur = entry.get_parent();
  while (cur) {
    if (cur.get_role_name() === "document web") {
      try { cur.grab_focus(); } catch (err) { if (!(err instanceof GLib.Error)) throw err; }
      return;
    }
    cur = cur.get_parent();
  }
}

function contextMenu(entry, focus) {
  if (focus && !entry.grab_focus()) throw Error("Could not focus the reply box");
  // The menu opens in the middle of its node, and the middle of long text is out of sight: this is the part in view.
  const target = entry.get_parent().get_parent();
  const menu = Array.from({ length: target.get_n_actions() }, (_, i) => i).find(i => target.get_action_name(i) === "showContextMenu");
  if (menu === undefined || !target.do_action(menu)) throw Error("Could not open the reply menu");
}
/** Where Paste puts it: the menu selects a misspelled word it opens on, and Paste would take that word's place. */
function caretAtEnd(entry) {
  const last = children(entry).at(-1);
  if (last && !isEmpty(entry)) A.Text.prototype.set_caret_offset.call(last, A.Text.prototype.get_character_count.call(last));
}
const menuItem = (app, name) => find(app, node => node.get_role() === A.Role.MENU_ITEM && showing(node) && nameOf(node).split(" ")[0] === name);

const input = () => idleMillis() <= Date.now() - Number(since);
const activity = () => !own && input();

/** A dialog holds back other sessions' mail, and a press, since what is pressed can't be reached behind one. */
const dialogHolds = app => atOnce || (own && !act) ? "" : dialogs(app);

// The whole application, not just the page: a native permission sheet can be a sibling window of the chat.
function dialogs(node) {
  if (node.get_role() === A.Role.PARAGRAPH || node.get_role() === A.Role.STATIC) return "";
  // Notices stand in a corner, over nothing.
  if (nameOf(node) === "Notifications" && node.get_role() === A.Role.LANDMARK) return "";
  if (showing(node) && (node.get_role() === A.Role.DIALOG || node.get_role() === A.Role.FILE_CHOOSER || state(node, A.StateType.MODAL) ||
      node.get_attributes()["xml-roles"]?.includes("dialog"))) return "Desktop has an open dialog";
  for (const child of children(node)) {
    const reason = dialogs(child);
    if (reason) return reason;
  }
  return "";
}

const isPermission = node => nameOf(node).startsWith("Permission request:");
const isField = node => node.get_attributes().class?.includes("cds-question-field");
const askedHere = app => inPage(app, node => isPermission(node) || isField(node));

/** What stands in the way of words in this chat. Words sent while it asks something would answer it. */
function inTheWay(app) {
  const reason = dialogHolds(app);
  if (reason) return reason;
  const asked = askedHere(app);
  if (!asked.length || (act?.kind === "reply" && !asked.some(isPermission))) return "";
  return asked.some(isPermission) ? "Desktop is asking for permission or an answer" : "Desktop is asking a question, and words sent now would be the answer";
}

/** Whether he left an answer half given on the page he is on: leaving would lose it. A draft is kept. */
const halfAnswered = app => find(app, node => showing(node) && node.get_attributes().class?.includes("cds-question-row") &&
  (state(node, A.StateType.CHECKED) || state(node, A.StateType.PRESSED))).length > 0 || find(app, node => showing(node) && isField(node) && textOf(node).trim()).length > 0;

function idleMillis() {
  const argv = GLib.getenv("WAYLAND_DISPLAY") ?
    ["busctl", "--user", "call", "org.gnome.Mutter.IdleMonitor", "/org/gnome/Mutter/IdleMonitor/Core",
      "org.gnome.Mutter.IdleMonitor", "GetIdletime"] : ["xprintidle"];
  const [, out, err, status] = GLib.spawn_sync(null, argv, null, GLib.SpawnFlags.SEARCH_PATH, null);
  const elapsed = Number(new TextDecoder().decode(out).trim().replace(/^t /, ""));
  if (status || !Number.isFinite(elapsed)) throw Error("Cannot measure desktop activity: " + new TextDecoder().decode(err));
  return elapsed;
}

function threshold(app) {
  if (own) return 0;
  // Mutter exposes the seat idle time, not a reliable foreground window.
  if (GLib.getenv("WAYLAND_DISPLAY")) return 60000;
  const active = node => children(node).some(n => n.get_role() === A.Role.FRAME && state(n, A.StateType.ACTIVE));
  if (active(app)) return 60000;
  return children(desktop).some(other => other.get_process_id() !== Number(pid) && active(other)) ? 5000 : 60000;
}

/** What Desktop logged since this began, up to this moment. */
function logged() {
  const file = Gio.File.new_for_path(log.path).read(null);
  file.seek(log.from, GLib.SeekType.SET, null);
  const all = Gio.MemoryOutputStream.new_resizable();
  all.splice(file, 3, null);
  return rowsOf(new TextDecoder().decode(all.steal_as_bytes().get_data() ?? new Uint8Array()));
}
const isOver = () => Boolean(act) && over(act, logged());

let pieceStep = "menu";
let clearStep = "select";
let clearMenuOpen = false;

function clearBox(app, entry) {
  if (isEmpty(entry)) { blurEntry(entry); return true; }
  if (!clearMenuOpen) {
    contextMenu(entry, true);
    clearMenuOpen = true;
    later(60);
    return false;
  }
  const label = clearStep === "select" ? "Select" : "Cut";
  const items = menuItem(app, label).filter(enabled);
  if (items.length !== 1) return false;
  click(items[0]);
  clearMenuOpen = false;
  if (clearStep === "select") {
    clearStep = "cut";
    later(60);
    return false;
  }
  clearStep = "select";
  later(80);
  return false;
}

function perform(app, editor) {
  const { entry, send } = editor;
  if (action === "submit") {
    if (!holds(entry, text)) {
      if (input()) { blurEntry(entry); outcome = EDITED; return true; }
      return false;
    }
    if (!send || !enabled(send)) return false;
    // A question is in the log before it is on screen, and words sent then would answer it.
    if (inTheWay(app) || activity() || (!act?.request && openRequests(logged()).length)) { outcome = INTERRUPTED; return true; }
    if (isOver()) { outcome = OVER; return true; }
    if (!isHere(documentUri(entry)) || !isHere(documentUri(send)) || !holds(entry, text)) { outcome = EDITED; return true; }
    click(send);
    return true;
  }
  if (action === "ready") return true;
  if (action === "paste-piece") {
    if (pieceStep === "menu") {
      if (!draft && !isEmpty(entry)) { outcome = EDITED; return true; }
      if (!holds(entry, draft ?? "")) { outcome = EDITED; return true; }
      if (input()) { outcome = INTERRUPTED; return true; }
      contextMenu(entry, true);
      pieceStep = "paste";
      later(60);
      return false;
    }
    const choices = menuItem(app, "Paste");
    if (choices.length !== 1) return false;
    if (input()) { blurEntry(entry); outcome = INTERRUPTED; return true; }
    caretAtEnd(entry);
    click(choices[0]);
    pasted = true;
    later(80);
    return false;
  }
  throw Error("Unknown action");
}
/** Paste was pressed. It can take seconds to land behind another window, and until it has, nothing can take it back. */
let pasted = false;

function back(app) {
  if (dialogs(app) || activity()) return;
  const buttons = inPage(app, node => isButton(node) && nameOf(node) === "Back").filter(enabled);
  if (buttons[0] && !activity()) click(buttons[0]);
}

// ---- Presses. Each looks for the one thing it is tied to, waits until it has stood still, and asks the log again right before it presses.

const plain = label => label.replace(/\s*\(recommended\)\s*$/i, "");
/** The rows of a question's options, when they are the ones he was shown, in their order. */
function optionRows(panel, options) {
  const rows = find(panel, node => ["toggle button", "check box"].includes(node.get_role_name()) && node.get_attributes().class?.includes("cds-question-row"));
  return rows.length === options.length && rows.every((row, i) => nameOf(row).includes(plain(options[i]))) ? rows : undefined;
}

const picked = new Set();
/** The next press that `act` asks for: the node, or null once all are done; undefined while it isn't shown. */
function nextPress(app) {
  if (act.kind === "stop") return only(inPage(app, node => isButton(node) && nameOf(node) === "Stop response"));
  if (act.kind === "permission") {
    const panel = only(inPage(app, isPermission));
    return panel && only(find(panel, node => isButton(node) && nameOf(node) === (act.choice === "once" ? "Allow once" : "Decline")));
  }
  if (act.kind === "card") {
    const card = find(app, node => node.get_attributes().id?.endsWith(act.card))[0];
    if (!card) return earlier(app);
    const row = optionRows(card, act.options)?.[act.option];
    if (row && !showing(row)) { row.scroll_to(A.ScrollType.ANYWHERE); return undefined; }
    return row;
  }
  // A question tool's own prompt, which can ask several in turn.
  const panel = only(inPage(app, node => node.get_role() === A.Role.PANEL && / Choose one (or more )?of \d+ options?\./.test(nameOf(node))));
  if (!panel) return picked.size === act.answers.length ? null : undefined;
  const at = act.answers.findIndex(({ question }) => nameOf(panel).startsWith(question + " Choose"));
  const answer = act.answers[at];
  const rows = answer && optionRows(panel, answer.options);
  if (!rows) return undefined;
  if (!answer.many) return picked.has(at) ? sendAll(app) : Object.assign(rows[answer.chosen[0]], { done: () => picked.add(at) });
  const wrong = rows.find((row, i) => state(row, A.StateType.CHECKED) !== answer.chosen.includes(i));
  if (wrong) return wrong;
  picked.add(at);
  return sendAll(app) ?? only(inPage(app, node => isButton(node) && nameOf(node) === "Next question").filter(enabled));
}
const only = nodes => nodes.length === 1 ? nodes[0] : undefined;
const sendAll = app => picked.size === act.answers.length ? only(inPage(app, node => isButton(node) && ["Send", "Send all"].includes(nameOf(node))).filter(enabled)) : undefined;

/** Only the last messages of a chat are laid out; bringing its first one into view lays out those before it. */
let brought = "";
function earlier(app) {
  const feed = find(app, node => nameOf(node) === (at.includes("thread=") ? "Thread messages" : "Chat messages") && showing(node))[0];
  const first = feed && find(feed, node => node.get_role_name() === "article")[0];
  if (first && nameOf(first) !== brought) {
    brought = nameOf(first);
    extend();
    first.scroll_to(A.ScrollType.TOP_EDGE);
  }
  return undefined;
}

/**
 * A thread Desktop hasn't shown since it started: its address opens the project without it. The project's own list has
 * a link to each thread by that very address.
 */
let followed = false;
function openThread(app) {
  const project = at.split("?")[0];
  if (followed || project === at) return;
  const links = [];
  (function collect(node) {
    if (node.get_role_name() === "link" && showing(node) && documentUri(node) === project && node.get_hyperlink()?.get_uri(0) === at) links.push(node);
    children(node).forEach(collect);
  })(app);
  if (!links.length || activity()) return;
  followed = true;
  click(links[0]);
  extend();
}

let steady = { key: "", from: 0 };
function press(app) {
  const reason = dialogHolds(app);
  if (reason) { outcome = picked.size ? 1 : INTERRUPTED; return true; }
  const node = nextPress(app);
  if (node === undefined) { openThread(app); return false; }
  if (node === null) return true;
  const key = nameOf(node) + picked.size;
  if (steady.key !== key) { steady = { key, from: Date.now() }; later(STEADY_MS); return false; }
  if (Date.now() - steady.from < STEADY_MS) return false;
  // Between two presses of one answer there is no way back, so only the first one gives way to him.
  if (activity() && !pressedAny) { outcome = INTERRUPTED; return true; }
  if (isOver()) { outcome = pressedAny ? 0 : OVER; return true; }
  pressedAny = true;
  click(node);
  node.done?.();
  extend();
  steady = { key: "", from: 0 };
  if (act.kind !== "question") return true;
  // A single choice is sent by its own press.
  if (picked.size === act.answers.length && (act.answers.length === 1 && !act.answers[0].many)) return true;
  if (["Send", "Send all"].includes(nameOf(node))) return true;
  later(300);
  return false;
}
let pressedAny = false;

// ---- One step.

const loop = new GLib.MainLoop(null, false);
let failure;
let waiting = "";
let idleTimer = 0;
let expiry = 0;
let scheduled = false;
let undo = "open";
let opened = 0;

/** Says what it waits for, and goes on once that is over. */
function waitFor(reason) {
  if (expiry) { GLib.source_remove(expiry); expiry = 0; }
  if (waiting !== reason && action !== "look") print(JSON.stringify({ session, id, status: "waiting", reason }));
  waiting = reason;
  return false;
}
/** The same, but a step that has his window for it ends, and frees it meanwhile. */
function hold(reason) {
  waitFor(reason);
  if (action !== "ready" && action !== "look") return false;
  outcome = WAITS;
  return true;
}

const hasFile = app => inPage(app, node => isButton(node) && node.get_attributes().class?.includes("cds-attachment-corner")).length > 0;

/** What stands in the box that has Desktop's own focus, whatever chat it is in. */
function focusedText(node) {
  if (node.get_role_name() === "entry" && state(node, A.StateType.FOCUSED)) return lines(node).join("\n");
  for (const child of children(node)) {
    const found = focusedText(child);
    if (found !== undefined) return found;
  }
  return undefined;
}
/**
 * Whether he types in Desktop now: his next keys would go into the chat that opens, or take the place of his draft. Read
 * from the box itself, for half a second while keys are pressed: on Wayland Desktop's window reads as active behind
 * another one too.
 */
let typed;
function typesThere(app) {
  if (idleMillis() >= 1000) return "no";
  const text = focusedText(app), now = Date.now();
  typed ??= { text, since: now, changed: 0 };
  if (text !== typed.text) Object.assign(typed, { text, changed: now });
  later(250);
  if (now - typed.changed < 1000) return "yes";
  return now - typed.since < 500 ? "look again" : "no";
}

/** Pastes over his draft, which stays Desktop's to undo. Cut would leave it as what Desktop pastes from then on. */
let choice = "Select";
let choosing = false;
function pasteOver(app, entry) {
  if (!choosing) {
    // He wrote on meanwhile: nothing was touched yet, so it begins again with what stands there now.
    if (choice === "Select" && lines(entry).join("\n") !== draft) { outcome = EDITED; return true; }
    contextMenu(entry, true);
    choosing = true;
    later(200);
    return false;
  }
  const items = menuItem(app, choice).filter(enabled);
  if (items.length !== 1) return false;
  click(items[0]);
  choosing = false;
  if (choice === "Paste") pasted = true;
  choice = "Paste";
  later(200);
  return false;
}

/** Undoes what was pasted, piece by piece, while the box holds nothing but that, up to the draft that stood there. */
function withdraw(app) {
  const reason = dialogs(app);
  if (reason) return hold(reason);
  const editor = composer(app);
  if (!editor) return false;
  if (isEmpty(editor.entry) || lines(editor.entry).join("\n") === draft) return true;
  // Enter, deletion and edits are indistinguishable here. Reconcile the original audit offset instead of treating a
  // missing paste as undone.
  const now = lines(editor.entry).join("\n");
  if (!ink(text).includes(ink(now)) && input()) { outcome = EDITED; return true; }
  if (undo === "open") {
    if (!state(editor.entry, A.StateType.FOCUSED) || find(app, n => n.get_role() === A.Role.MENU_ITEM && showing(n)).length)
      return hold("Waiting for the pasted draft to regain focus");
    opened = Date.now();
    contextMenu(editor.entry, false);
    undo = "menu";
  }
  if (undo === "menu") {
    const items = menuItem(app, "Undo");
    if (items.length !== 1) return false;
    if (!isHere(documentUri(editor.entry)) || (!own && idleMillis() <= Date.now() - opened)) { outcome = EDITED; return true; }
    click(items[0]);
    undo = now;
    later(400);
    return false;
  }
  if (undo !== now) { undo = "open"; later(50); }
  return false;
}

function check() {
  if (action === "gap" || action === "gap-after" || action === "gap-press" || action === "rest") {
    if (atOnce && action !== "rest") return true;
    const idle = idleMillis();
    if (action === "gap-after" && Number(since) > 0 && idle > Date.now() - Number(since)) return true;
    const needed = action === "gap-press" ? 500 : action === "rest" ? 2000 : 10000;
    if (idle >= needed) return true;
    later(100);
    return hold(action === "gap" || action === "gap-after" ? "It goes in at the next pause in typing" : "The person is typing");
  }
  const app = children(desktop).find(node => node.get_process_id() === Number(pid));
  if (!app) return false;
  if (action === "back") { back(app); return true; }
  if (action === "withdraw") return withdraw(app);
  if (action === "clear") {
    const editor = composer(app);
    return editor ? clearBox(app, editor.entry) : false;
  }
  if (action === "press") return press(app);
  if (pasted) {
    const editor = composer(app);
    if (!editor) return false;
    if (holds(editor.entry, text)) {
      blurEntry(editor.entry);
      return true;
    }
    if (input() && !holds(editor.entry, draft ?? "")) {
      blurEntry(editor.entry);
      outcome = EDITED;
      return true;
    }
    return false;
  }
  if (action === "before" || action === "look") {
    const remaining = threshold(app) - idleMillis();
    if (remaining > 0) {
      if (!idleTimer && action === "before") idleTimer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, remaining, () => {
        idleTimer = 0;
        schedule();
        return GLib.SOURCE_REMOVE;
      });
      return hold("Desktop is in use");
    }
    if (own && !atOnce) {
      const types = typesThere(app);
      if (types === "yes") return hold("The person is typing in Desktop");
      if (types === "look again") return false;
    }
    const reason = dialogHolds(app);
    if (reason) return hold(reason);
    if (!children(app).some(frame => children(frame).length)) return false;
    const pages = [];
    (function collect(node) {
      if (node.get_role_name() === "document web" && documentUri(node)?.startsWith("app://localhost/") && showing(node)) pages.push(node);
      else children(node).forEach(collect);
    })(app);
    if (pages.length !== 1) return false;
    if (isHere(documentUri(pages[0]))) outcome = HERE;
    else if (!atOnce && halfAnswered(pages[0])) return hold("Desktop is asking a question");
    return true;
  }
  const reason = inTheWay(app);
  if (reason && action === "ready") return hold(reason);
  if (reason || activity()) { outcome = INTERRUPTED; return true; }
  const editor = composer(app);
  if (editor && action === "ready" && (!isEmpty(editor.entry) || (editor.send && enabled(editor.send)))) {
    // A file can't be taken out and put back, and it would go with the words.
    if (hasFile(app)) return hold("This chat has a draft with a file");
    // Only a stale record for this wake supplies an expected draft. Never accept a suffix or a person's edits.
    if (!own && draft && lines(editor.entry).join("\n") === draft) { outcome = HERE; return true; }
    // Of more lines only the last ones can be read, and the rest would be lost.
    if (!own || lines(editor.entry).length > 100) return hold("This chat has a draft");
    const types = typesThere(app);
    if (types === "yes") return waitFor("The person is typing in this chat");
    if (types === "look again") return false;
    print(JSON.stringify({ draft: lines(editor.entry).join("\n") }));
    outcome = DRAFT;
    return true;
  }
  if (editor && action === "over") return pasteOver(app, editor.entry);
  return editor ? perform(app, editor) : false;
}

function schedule() {
  if (scheduled) return;
  scheduled = true;
  GLib.idle_add(GLib.PRIORITY_DEFAULT_IDLE, () => {
    scheduled = false;
    try { if (check()) loop.quit(); } catch (err) {
      // The page went on to another while it was read.
      if (/accessible\/\d+ does not exist/.test(err.message)) later(100);
      else { failure = err; loop.quit(); }
    }
    return GLib.SOURCE_REMOVE;
  });
}
function later(ms) {
  GLib.timeout_add(GLib.PRIORITY_DEFAULT, ms, () => { schedule(); return GLib.SOURCE_REMOVE; });
}
/** Gives it another while to show: something it did moved the page on. */
function extend() {
  if (expiry) GLib.source_remove(expiry);
  // Paste does nothing once the lent keyboard went back to him, which his first key does.
  const lent = GLib.getenv("WAYLAND_DISPLAY") && ["paste-piece", "over", "clear"].includes(action);
  expiry = GLib.timeout_add(GLib.PRIORITY_DEFAULT, lent ? 1500 : 8000, () => {
    expiry = 0;
    if (lent) outcome = INTERRUPTED;
    else if (action === "press" && !pressedAny) outcome = NOT_SHOWN;
    else failure = Error(["submit", "paste-piece", "clear"].includes(action) ? "Check the draft in Desktop; it did not match the requested text." :
      action === "press" ? "Desktop did not go on after the first press." :
      "No matching reply box. Open Claude (Splice) with --force-renderer-accessibility and try again.");
    loop.quit();
    return GLib.SOURCE_REMOVE;
  });
}

const events = A.EventListener.new(event => {
  if (!idleTimer && event.source.get_process_id() === Number(pid)) schedule();
});
const watched = ["object:children-changed", "object:state-changed", "object:text-changed"];
for (const event of watched) events.register(event);
extend();
schedule();
loop.run();
for (const event of watched) events.deregister(event);
if (failure) { printerr(failure.message); System.exit(1); }
System.exit(outcome);
