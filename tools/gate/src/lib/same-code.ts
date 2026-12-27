// Compare source text, not the name sets used for test reach. Keep entire literals (including templates),
// backticks and escapes. Never interpret Java: javac expands Unicode escapes even inside a comment.
import { isComment } from "./kotlin-source/ast.ts";
import { kotlinParser, type TsNode } from "./kotlin-source/core.ts";
import { closed } from "./kotlin-source/strings.ts";

/** Only ordinary Kotlin source sets. A .kt in a resource tree can be data, including its comments. */
export function kotlinSource(path: string, dir: string): boolean {
  return path.startsWith(`${dir}/`) && /^src\/(main|test|testFixtures)\/kotlin\/.+\.kt$/.test(path.slice(dir.length + 1));
}

// Keep KDoc and directives verbatim: documentation can feed code generation, and a directive
// can change how a file is compiled or checked. Only ordinary prose is trivia.
function prose(comment: string): boolean {
  if (comment.startsWith("/**")) return false;
  const body = comment.startsWith("/*") ? comment.slice(2, -2) : comment.slice(2);
  return !/^[ \t*]*(?:[!#@>]|-X|[A-Z][A-Z0-9_]+\b|(?:language|noinspection|ktlint|detekt|region|endregion)\b)/m.test(body);
}

function codeOf(text: string): string | undefined {
  // The grammar reads ${ as interpolation in a multi-dollar string, even when it is literal.
  // A wrong closing quote could turn the rest of a string into a line comment.
  if (/\${2,}"|\0|\uFFFD|^#!/.test(text)) return undefined;
  // A lone CR ends a line comment. Keep offsets into the original, unnormalized literals.
  const source = text.replace(/\r(?!\n)/g, "\n");
  if (!closed(source, false)) return undefined;
  const tree = kotlinParser.parse(source);
  if (!tree) return undefined;
  try {
    if (tree.rootNode.hasError) return undefined;
    const parts: string[] = [];
    let at = 0;
    let gap = 0;
    const visit = (node: TsNode): boolean => {
      if (node.startIndex === node.endIndex) return true;
      if (node.childCount && node.type !== "string_literal" && node.type !== "character_literal" && !isComment(node)) {
        return node.children.every((child) => child !== null && visit(child));
      }
      const space = text.slice(at, node.startIndex);
      if (/[^ \t\r\n]/.test(space)) return false;
      // Tokens that touch must still touch. A newline can end a statement; a newline
      // inside a block comment is different both from that and from a single space.
      if (space.length) gap = Math.max(gap, /[\r\n]/.test(space) ? 3 : 1);
      const token = text.slice(node.startIndex, node.endIndex);
      at = node.endIndex;
      if (isComment(node) && prose(token)) {
        gap = Math.max(gap, /[\r\n]/.test(token) ? 2 : 1);
      } else {
        if (parts.length) parts.push(String(gap));
        parts.push(node.type, token);
        gap = 0;
      }
      return true;
    };
    if (!visit(tree.rootNode) || /[^ \t\r\n]/.test(text.slice(at))) return undefined;
    return parts.join("\0");
  } finally {
    tree.delete();
  }
}

/** Missing versions, scripts and ambiguous parses never justify skipping work. */
export function sameCode(before: string | undefined, after: string | undefined, path: string): boolean {
  if (!path.endsWith(".kt") || before === undefined || after === undefined) return false;
  const code = codeOf(before);
  return code !== undefined && code === codeOf(after);
}
