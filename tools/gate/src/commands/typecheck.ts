// `gate typecheck` — every tracked TypeScript file in a typechecked program, no file gaining a type
// error (src/lib/typecheck.ts). Fails closed: a census that could not run is exit 2, never a pass.
import { WallError, wall } from "../lib/typecheck.ts";
import { layout } from "../lib/repo.ts";
import { reportWall } from "../lib/wall-report.ts";

export const usage = "typecheck                            tsc over every program; every tracked .ts covered, no new type errors";

export function typecheck(argv: readonly string[]): number {
  if (argv.length > 0) {
    console.error(`gate typecheck: unknown argument(s) ${argv.join(" ")} — it takes none`);
    return 2;
  }
  return reportWall("typecheck", () => wall(layout().repoRoot), WallError);
}
