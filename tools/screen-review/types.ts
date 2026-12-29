// NEW: local screen-review proposals and feedback share one wire and disk contract.
export type Verdict = "pending" | "approved" | "declined";
export interface Screen {
  id: string;
  title: string;
  ready: boolean;
  why: string;
  value: string;
  dashboard: string;
}
export interface Pin {
  screen: string;
  id: string;
  x: number;
  y: number;
  width: number;
  text: string;
  at: string;
}
export interface ScreenFeedback {
  verdict: Verdict;
  at: string;
  pins: Pin[];
}
export interface Feedback {
  version: 1;
  screens: Record<string, ScreenFeedback>;
}
export type Mutation =
  | { screen: string; action: "verdict"; verdict: Verdict }
  | { screen: string; action: "pin"; id: string; x: number; y: number; width: number; text: string }
  | { screen: string; action: "delete-pin"; id: string };

/** Makes one edit in [feedback]. A review or pin it adds or rewrites carries [at]; a review already there keeps its time. */
export function applyMutation(feedback: Feedback, mutation: Mutation, at: string): ScreenFeedback {
  const review: ScreenFeedback = feedback.screens[mutation.screen] ?? { verdict: "pending", at, pins: [] };
  feedback.screens[mutation.screen] = review;
  if (mutation.action === "verdict") review.verdict = mutation.verdict;
  if (mutation.action === "delete-pin") review.pins = review.pins.filter((pin) => pin.id !== mutation.id);
  if (mutation.action === "pin") {
    const pin: Pin = { screen: mutation.screen, id: mutation.id, x: mutation.x, y: mutation.y, width: mutation.width, text: mutation.text, at };
    const index = review.pins.findIndex((p) => p.id === pin.id);
    if (index === -1) review.pins.push(pin);
    else review.pins[index] = pin;
  }
  return review;
}
