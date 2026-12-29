// One run of `bun tools/e2e …` against programs that stand in for the ones it starts. A stand-in is a Bun script the
// command finds on its PATH under the real program's name, so the command starts, watches and stops a real process.
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const CLI = join(import.meta.dir, "../../index.ts");

export interface Outcome {
  code: number;
  text: string;
}

export class Scene implements Disposable {
  readonly dir = mkdtempSync(join(tmpdir(), "e2e-harness-"));
  readonly bin = join(this.dir, "bin");
  readonly tmp = join(this.dir, "tmp");
  readonly env: Record<string, string> = { PATH: `${this.bin}:/usr/bin:/bin`, HOME: this.dir, TMPDIR: this.tmp };

  constructor() {
    mkdirSync(this.bin);
    mkdirSync(this.tmp);
  }

  path(name: string): string {
    return join(this.dir, name);
  }

  write(name: string, text: string | Uint8Array): string {
    writeFileSync(this.path(name), text);
    return this.path(name);
  }

  /** What a stand-in wrote beside its script, or nothing if it never did. */
  read(name: string): string {
    return existsSync(join(this.bin, name)) ? readFileSync(join(this.bin, name), "utf8") : "";
  }

  /** Puts [source], a Bun script, on the command's PATH as [name]. */
  program(name: string, source: string): void {
    writeFileSync(join(this.bin, `${name}.ts`), source);
    writeFileSync(join(this.bin, name), `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(join(this.bin, `${name}.ts`))} "$@"\n`);
    chmodSync(join(this.bin, name), 0o755);
  }

  start(args: string[], env: Record<string, string> = {}): Bun.Subprocess<"ignore", "pipe", "pipe"> {
    return Bun.spawn([process.execPath, CLI, ...args], { env: { ...this.env, ...env }, stdin: "ignore", stdout: "pipe", stderr: "pipe" });
  }

  async run(args: string[], env: Record<string, string> = {}): Promise<Outcome> {
    const child = this.start(args, env);
    const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
    return { code, text: stdout + stderr };
  }

  [Symbol.dispose](): void {
    rmSync(this.dir, { recursive: true, force: true });
  }
}
