// What Desktop's own logs say of the thing a request is tied to. Read by main.ts (Bun) and composer.js (GJS).
// audit.jsonl holds turns and permission requests; the session transcript holds decision cards.

const ENDED = new Set(["completed", "cancelled", "discarded", "refused"]);

/** What can be seen of some words: no spaces, no invisible characters. */
export const ink = text => text.replace(/[\s\p{C}]/gu, "");

/** Rows of whole lines; the last piece of a line still being written is left out. */
export function rowsOf(text) {
  return text.split("\n").slice(0, -1).flatMap(line => {
    // A tail can begin inside a line.
    try { return line ? [JSON.parse(line)] : []; } catch { return []; }
  });
}

const startsTurn = row => row.type === "command_lifecycle" && row.state === "started";
const endsTurn = (row, turn) => row.type === "result" ||
  (row.type === "command_lifecycle" && row.command_uuid === turn && ENDED.has(row.state));

/** The running turn, named by the first message it took: later ones can join it while it runs. */
export function runningTurn(rows) {
  let turn;
  for (const row of rows) {
    if (turn && endsTurn(row, turn)) turn = undefined;
    else if (!turn && startsTurn(row)) turn = row.command_uuid;
  }
  return turn;
}

/**
 * Permission requests, questions included, that nothing has answered or ended, the oldest first: Desktop shows that one
 * alone, and keeps it up while others join behind it. It writes no answer for one it took back, so a request is also
 * over once its call has a result, and one that names no call (Desktop's own browser) once the session goes on.
 */
export function openRequests(rows) {
  const open = new Map(), calls = new Map();
  const keyOf = (tool, input) => tool + " " + JSON.stringify(input);
  for (const row of rows) {
    if (row.type === "result" || (row.type === "system" && row.subtype === "init")) { open.clear(); calls.clear(); }
    else if (row.subtype === "permission_request") open.set(row.uuid, { ...row, call: calls.get(keyOf(row.tool_name, row.tool_input)) });
    else if (row.subtype?.startsWith("permission_")) open.delete(row.uuid);
    else if (row.type === "assistant" || row.type === "user") {
      for (const block of Array.isArray(row.message?.content) ? row.message.content : []) {
        if (block.type === "tool_use") calls.set(keyOf(block.name, block.input), block.id);
        if (block.type === "tool_result") for (const [id, asked] of open) if (asked.call === block.tool_use_id) open.delete(id);
      }
      if (row.type === "assistant") for (const [id, asked] of open) if (!asked.call) open.delete(id);
    }
  }
  return [...open.values()];
}

/** Whether a row says this card was answered. One card's id can begin another's. */
const answersCard = (row, card) =>
  JSON.stringify(row).split("The user answered your decision card " + card).slice(1).some(rest => !/^\w/.test(rest));
const closesCard = (row, card) => answersCard(row, card) || (row.type === "assistant" && Array.isArray(row.message?.content) &&
  row.message.content.some(block => block.type === "tool_use" && block.name === "mcp__session_info__close_decision" && block.input?.message_id === card));

/** Whether these later rows say that what `act` names is over. */
export function over(act, rows) {
  if (act.kind === "stop") return rows.some(row => endsTurn(row, act.turn));
  if (act.card) return rows.some(row => closesCard(row, act.card));
  // Desktop can also allow it itself, or take it back.
  return rows.some(row => row.type === "result" ||
    (row.uuid === act.request && row.subtype !== "permission_request" && row.subtype?.startsWith("permission_")));
}

/** Desktop's own words for the press of a card's option. While a turn runs, it logs them without the card's id. */
const chose = (row, label) => row.type === "user" && !row.isReplay && typeof row.message?.content === "string" &&
  row.message.content.startsWith(`Chose "${label.replace(/\s*\(recommended\)\s*$/i, "")}"`);

/** Whether these later rows show that Desktop took it. */
export function took(act, rows) {
  if (act.kind === "stop") return over(act, rows);
  if (act.kind === "card") return rows.some(row => chose(row, act.options[act.option]) || answersCard(row, act.card));
  return rows.some(row => row.subtype === "permission_response" && row.uuid === act.request);
}
