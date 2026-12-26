/** A line of Desktop's audit log. */
export type Row = {
  type?: string; subtype?: string; uuid?: string; state?: string; command_uuid: string; isReplay?: boolean; call?: string;
  message?: { content?: unknown };
};

/** One question of a question prompt, as he was shown it, and what he chose, by position. */
export type Answer = { question: string; options: string[]; many: boolean; chosen: number[] };

/** What a signed request does, and the one thing it is tied to: that turn, that request or that card. */
export type Act =
  | { kind: "stop"; turn: string; card?: undefined; request?: undefined }
  | { kind: "permission"; request: string; choice: "once" | "deny"; card?: undefined }
  | { kind: "question"; request: string; answers: Answer[]; card?: undefined }
  | { kind: "card"; card: string; options: string[]; option: number; request?: undefined }
  | { kind: "reply"; text: string; card?: string; request?: string };

export function ink(text: string): string;
export function rowsOf(text: string): Row[];
export function runningTurn(rows: Row[]): string | undefined;
export function openRequests(rows: Row[]): Row[];
export function over(act: Act, rows: Row[]): boolean;
export function took(act: Act, rows: Row[]): boolean;
