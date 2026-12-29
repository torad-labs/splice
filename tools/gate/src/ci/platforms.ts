import { appendFileSync } from "node:fs";
import { readLadder } from "../commands/hook.ts";
import { ciChanges } from "../lib/ci-selection.ts";
import { layout } from "../lib/repo.ts";
import { lintRule, matchesAny } from "../lib/scope.ts";
import { pullRequestBase } from "./pr-base.ts";

// The Gradle planner owns module/fixture consumers. These are the extra OS-specific
// proofs. Narrow only known inputs; a new or shared build/runtime path runs both.
export function platformLanes(changed?: readonly string[], comments: ReadonlySet<string> = new Set()) {
  if (!changed) return { macos: ["all"], docker: ["all"] };
  // Never skip macOS when the ladder assigned it a journey, even on a comment-only change.
  const journeyInputs = readLadder(layout().repoRoot).filter(({ task }) => task === "envE2eMatrix" || task === "e2eFullMatrix")
    .flatMap(({ inputs }) => inputs ?? []);
  let portable = changed.length === 0, packaged = portable, docker = portable;
  for (const path of changed) {
    if ((lintRule(path) || comments.has(path)) && !matchesAny(journeyInputs, path)) continue;
    if (matchesAny(["*.md", "docs/**", "tools/gate/test/**", "tools/console/*.test.ts", "quality/rules/**",
      "app/src/main/resources/console/**", ".github/workflows/coverage.yml"], path)) continue;
    if (matchesAny(["tools/e2e/docker/**", ".github/workflows/e2e-docker.yml"], path)) {
      docker = true;
    } else if (matchesAny(["tools/e2e/test/**", "fixtures/conformance/**"], path)) {
      packaged = true;
    } else if (matchesAny(["install.sh", "app/src/main/dist/**", "tools/release/**"], path)) {
      packaged = docker = true;
    } else if (matchesAny(["**/src/test/**", "**/src/testFixtures/**"], path)) {
      portable = true;
    } else {
      portable = packaged = docker = true;
      break;
    }
  }
  return {
    macos: [...(portable ? ["portable"] : []), ...(packaged ? ["packaged"] : [])],
    docker: docker ? ["fresh", "upgrade"] : [],
  };
}

if (import.meta.main) {
  const root = process.cwd();
  const diff = process.env.GITHUB_EVENT_NAME === "pull_request"
    ? ciChanges(root, pullRequestBase(root, process.env.PR_HEAD_SHA ?? ""))
    : undefined;
  for (const [platform, lanes] of Object.entries(platformLanes(diff?.changed, diff?.comments))) {
    const selection = platform + "=" + JSON.stringify(lanes);
    console.log(selection);
    appendFileSync(process.env.GITHUB_OUTPUT!, selection + "\n");
  }
}
