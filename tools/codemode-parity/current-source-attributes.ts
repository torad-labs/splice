/** The end of the block comment that opens at `at`; Rust's nest. */
function blockCommentEnd(text: string, at: number): number {
  let depth = 1; const edge = /\/\*|\*\//g; edge.lastIndex = at + 2;
  while (depth) { const next = edge.exec(text); if (!next) throw new Error("unterminated Rust comment"); depth += next[0] === "/*" ? 1 : -1; }
  return edge.lastIndex;
}
/** Byte spans of the outer attributes (`#[…]`) of a Rust source. Comments, strings and characters cannot open or close one. */
export function rustAttributeSpans(source: Uint8Array): Array<{ start: number; end: number }> {
  // Latin-1 keeps one character per byte, so every index below is a byte offset.
  const text = Buffer.from(source).toString("latin1"), spans: Array<{ start: number; end: number }> = [];
  const token = /\/\/[^\n]*|\/\*|\b(?:b|c)?r(#*)"|(?:\b[bc])?"|(?:\bb)?'(?:\\(?:x[0-9a-fA-F]{2}|u\{[^}]*\}|[^xu])|[^\\'\x80-\xff]|[\x80-\xff]{2,4})'|#\[|[[\]]/g;
  const open: Array<number | undefined> = [];
  for (let match = token.exec(text); match; match = token.exec(text)) {
    const at = match.index, found = match[0];
    if (found === "/*") token.lastIndex = blockCommentEnd(text, at);
    else if (found.endsWith('"') && !found.startsWith("//")) {
      const raw = /r#*"$/.test(found), close = raw ? new RegExp(`"${match[1]}`, "g") : /(?:\\[\s\S]|[^"\\])*"/y;
      close.lastIndex = token.lastIndex;
      if (!close.exec(text)) throw new Error("unterminated Rust string");
      token.lastIndex = close.lastIndex;
    } else if (found === "#[") open.push(at);
    else if (found === "[") open.push(undefined);
    else if (found === "]") { const start = open.pop(); if (start !== undefined) spans.push({ start, end: at + 1 }); }
  }
  return spans;
}

/** The function an attribute belongs to: only other attributes, comments and space may stand between the two. */
export function attributedFunction<T extends { start: number }>(source: Uint8Array, start: number, end: number, functions: T[]): T | undefined {
  const spans = rustAttributeSpans(source), own = spans.find(span => span.start < start && end < span.end); if (!own) return undefined;
  const text = Buffer.from(source).toString("latin1");
  for (let at = own.end; ;) {
    at += /^(?:\s|\/\/[^\n]*(?:\n|$))*/.exec(text.slice(at))![0].length;
    if (text.startsWith("/*", at)) { at = blockCommentEnd(text, at); continue; }
    const unit = functions.find(item => item.start === at); if (unit) return unit;
    const next = spans.find(span => span.start === at); if (!next) return undefined;
    at = next.end;
  }
}
