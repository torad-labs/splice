// `gate module-law` reads build scripts as text: what is commented out or quoted as an example is not a dependency, and what
// is declared is refused wherever it stands.
import { afterAll, expect, test } from "bun:test";
import { mkdirSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { standInScanner } from "./gate-checkout.ts";

const { dir, gate } = standInScanner({
  "settings.gradle.kts": ["core", "feature", "app"].map((m) => `include(":${m}")\nproject(":${m}").projectDir = file("${m}")\n`).join(""),
  "gradle/module-law.txt": ":core ->\n:feature -> :core\n",
});
afterAll(() => rmSync(dir, { recursive: true, force: true }));

const EXAMPLES = `// implementation(project(":app"))
/* api(project(":app")) /* nested */ implementation(project(":app")) */
val quote = '"' // compileOnly(project(":app"))
val help = """
    implementation(project(":app"))
"""
dependencies {
    implementation(project(":core")) // runtimeOnly(project(":app"))
}
`;
const judge = (script: string) => {
  mkdirSync(join(dir, "feature"), { recursive: true });
  writeFileSync(join(dir, "feature", "build.gradle.kts"), script);
  return gate("module-law");
};

test("a dependency that is commented out or quoted as an example is not one", () => {
  expect(judge(EXAMPLES)).toMatchObject({ status: 0, stderr: "" });
});

test("a declared dependency the law forbids is refused by name, after comments, strings and links", () => {
  const ran = judge(`${EXAMPLES}val site = "https://example.invalid/*"\ndependencies { implementation( /* why */ project(":app")) }\n`);
  expect(ran.status).toBe(1);
  expect(ran.stderr).toContain(":feature may not depend on :app (implementation, feature/build.gradle.kts");
});
