import { appendFileSync } from "node:fs";
import { pathsSince } from "../commands/hook.ts";
import { matchesAny } from "../lib/scope.ts";
import { pullRequestBase } from "./pr-base.ts";

// The Gradle planner owns module/fixture consumers. These are the extra OS-specific
// proofs. Narrow only known inputs; a new or shared build/runtime path runs both.
export function platformLanes(changed?: readonly string[]) {
  if (!changed) return { macos: ["all"], docker: ["all"] };
  let portable = false, packaged = false, docker = false;
  for (const path of changed) {
    if (matchesAny(["*.md", "docs/**", "tools/gate/test/**", "quality/rules/**",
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
  const changed = process.env.GITHUB_EVENT_NAME === "pull_request"
    ? pathsSince(root, pullRequestBase(root, process.env.PR_HEAD_SHA ?? ""))
    : undefined;
  for (const [platform, lanes] of Object.entries(platformLanes(changed))) {
    const selection = platform + "=" + JSON.stringify(lanes);
    console.log(selection);
    appendFileSync(process.env.GITHUB_OUTPUT!, selection + "\n");
  }
}
