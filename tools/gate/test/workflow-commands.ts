/** What stands before a command's program: a shell keyword, a wrapper that runs it, or an assignment for it alone. */
const BEFORE_THE_PROGRAM = /^(?:(?:if|then|elif|else|while|until|do|!|\{|time|exec|env|sudo)\s+|[A-Za-z_]\w*=(?:"[^"]*"|'[^']*'|\S*)\s+)+/;

/** The commands a workflow step's script runs, each from its program on. A comment is none, and text a command only prints is
 *  part of that command, so a name found at the start of one of these is a program that runs. */
export function commandsOf(script = ""): string[] {
  const text = script.replaceAll("\\\n", " ");
  const commands: string[] = [];
  let command = "";
  let quote = "";
  const end = (): void => {
    const run = command.trim().replace(BEFORE_THE_PROGRAM, "");
    if (run !== "") commands.push(run);
    command = "";
  };
  for (let at = 0; at < text.length; at++) {
    const char = text[at]!;
    if (quote !== "") {
      if (char === quote) quote = "";
      command += char;
    } else if (char === "#" && /(?:^|\s)$/.test(command)) {
      while (at + 1 < text.length && text[at + 1] !== "\n") at++;
    } else if (/[\n;&|()]/.test(char)) {
      end();
    } else {
      if (char === "'" || char === '"') quote = char;
      command += char;
    }
  }
  end();
  return commands;
}
