// What Desktop's own logs say of the thing a request is tied to. Read by main.ts (Bun) and composer.js (GJS).
// audit.jsonl holds turns and permission requests; the session transcript holds decision cards.

const ENDED = new Set(["completed", "cancelled", "discarded", "refused"]);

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

/** Permission requests, questions included, that nothing has answered or ended. */
export function openRequests(rows) {
  const open = new Map();
  for (const row of rows) {
    if (row.type === "result" || (row.type === "system" && row.subtype === "init")) open.clear();
    else if (row.subtype === "permission_request") open.set(row.uuid, row);
    else if (row.subtype === "permission_response") open.delete(row.uuid);
  }
  return [...open.values()];
}

const closesCard = (row, card) => {
  const line = JSON.stringify(row);
  return line.includes(card) && (line.includes("The user answered your decision card " + card) ||
    (row.type === "assistant" && line.includes("mcp__session_info__close_decision")));
};

/** Whether these later rows say that what `act` names is over, or no longer the only one of its kind. */
export function over(act, rows) {
  if (act.kind === "stop") return rows.some(row => endsTurn(row, act.turn));
  if (act.card) return rows.some(row => closesCard(row, act.card));
  return rows.some(row => row.type === "result" || row.subtype === "permission_request" ||
    (row.subtype === "permission_response" && row.uuid === act.request));
}

/** Whether these later rows show that Desktop took it. */
export function took(act, rows) {
  if (act.kind === "stop") return over(act, rows);
  if (act.kind === "card") return rows.some(row => JSON.stringify(row).includes("The user answered your decision card " + act.card));
  return rows.some(row => row.subtype === "permission_response" && row.uuid === act.request);
}
