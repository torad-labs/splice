import { readLadder } from "../commands/hook.ts";
import { layout } from "../lib/repo.ts";
import { lintRule, matchesAny } from "../lib/scope.ts";

// The Gradle planner owns module/fixture consumers. These are the extra macOS
// proofs. Narrow only known inputs; a new or shared build/runtime path runs both.
export function macLanes(changed?: readonly string[], comments: ReadonlySet<string> = new Set()): string[] {
  if (!changed) return ["all"];
  // Never skip macOS when the ladder assigned it a journey, even on a comment-only change.
  const journeyInputs = readLadder(layout().repoRoot).filter(({ task }) => task === "envE2eMatrix" || task === "e2eFullMatrix")
    .flatMap(({ inputs }) => inputs ?? []);
  let portable = changed.length === 0, packaged = portable;
  for (const path of changed) {
    if ((lintRule(path) || comments.has(path)) && !matchesAny(journeyInputs, path)) continue;
    if (matchesAny(["*.md", "docs/**", "tools/gate/test/**", "tools/console/*.test.ts", "quality/rules/**",
      "app/src/main/resources/console/**", "tools/e2e/docker/**",
      ".github/workflows/coverage.yml", ".github/workflows/e2e-docker.yml"], path)) continue;
    if (matchesAny(["tools/e2e/test/**", "fixtures/conformance/**", "install.sh", "app/src/main/dist/**", "tools/release/**"], path)) {
      packaged = true;
    } else if (matchesAny(["**/src/test/**", "**/src/testFixtures/**"], path)) {
      portable = true;
    } else {
      portable = packaged = true;
      break;
    }
  }
  return [...(portable ? ["portable"] : []), ...(packaged ? ["packaged"] : [])];
}

// What the Docker journeys do not test. Anything else starts them.
const NOT_IN_DOCKER = ["*.md", "docs/**", "**/src/test/**", "**/src/testFixtures/**", "app/src/main/resources/console/**", "fixtures/conformance/**",
  "quality/rules/**", "tools/console/*.test.ts", "tools/e2e/test/**", "tools/gate/test/**", ".github/workflows/coverage.yml"];

/** The Docker lanes a pull request's [changed] files need. None without them: main's push starts e2e-docker.yml itself. */
export function dockerLanes(changed: readonly string[] = []): string[] {
  return changed.some((path) => !matchesAny(NOT_IN_DOCKER, path)) ? ["fresh", "upgrade", "sessions"] : [];
}
