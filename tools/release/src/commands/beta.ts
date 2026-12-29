// `release beta <version>` — a beta cut on this machine, outside release.yml, so it carries no attestation (2026-10-13:
// local betas, no attestation; written while GitHub Actions was locked, and still how this verb works now
// that it runs). Releases are built from main only (2026-10-13), so this command bumps and pushes nothing: the
// version bump reaches main through a pull request like any other change. The command
//
//   1. checks    that origin/main says <version> in the launcher, core's Versions and package.json, and that
//                its CHANGELOG.md has the version's own section;
//   2. builds    the reproducible jar and the staged bundle in a throwaway tree of its own under /tmp at that main sha,
//                through `gate slot` like every gradle run here, with release.yml's steps: stageRelease with the
//                tag threaded in, `release accept`, and the hub pair checked against mcp-hub.sha256;
//   3. publishes the accepted dist/ on splice.torad.ai/download (`release publish`, the keyring's bucket token),
//                where the beta channel's updater and install.sh download it, and pushes the git tag v<version>
//                at that main sha (no GitHub Release).
//
// The tag goes out last, so a run can end with the beta live and no tag on origin. The next run for that version builds
// nothing: it tags the commit the published PROVENANCE.md names.
//
// The MCP hub pair is never linked in the tree: Kotlin/Native writes each source file's absolute path into the
// binary, so a tree build cannot hash to the qualified pair. The kept folder under
// artifacts/mcp-hub whose two binaries hash to the pins is placed where stageRelease reads them, and the link
// tasks are excluded.
//
// PROVENANCE.md gains its local-build section in the tree before the jar is built, because the jar embeds it and
// `release accept` requires the staged copy to equal the embedded one byte for byte. The repository's
// docs/PROVENANCE.md is not changed.
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { HUB_PINS as PINS, Refusal, runner, sha256 } from "../lib/builds.ts";
import { releaseNotes } from "../lib/changelog.ts";
import { ALL_PLATFORMS } from "../lib/dist.ts";
import { SITE } from "../lib/downloads.ts";
import { HUB_LINK_EXCLUDES } from "../lib/workflow.ts";
import { publishDist } from "./publish.ts";

export const usage =
  "beta <X.Y.Z-beta.N>                  cut a local, unattested beta from origin/main: build in /tmp, accept, publish on splice.torad.ai, and tag";

const HUB_KEPT = "../artifacts/mcp-hub";
const HUB_STAGE = "integrations/mcp-hub/build/bin/linuxX64";
const HUB = ["holder", "front"] as const;
const BETA = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)-beta\.(0|[1-9]\d*)$/;

/** The three version markers, as main must spell them for the version being cut. */
const MARKERS: readonly (readonly [string, (v: string) => string])[] = [
  ["app/src/main/dist/bin/splice-launch", (v) => `SPLICE_GATEWAY_VERSION="${v}"`],
  ["core/src/main/kotlin/splice/core/Versions.kt", (v) => `public const val GATEWAY_VERSION: String = "${v}"`],
  ["package.json", (v) => `  "version": "${v}",`],
];

const run = runner("beta");

/** Parse the native build's checksum format once for selection and final staged-byte verification. */
function parseHubPins(text: string): Map<string, string> {
  return new Map(
    text.split("\n").filter(Boolean).map((line) => {
      const [hash, name] = line.split(/\s+/);
      if (!hash || !name) throw new Refusal(`release beta: malformed native checksum line in ${PINS}`);
      return [name, hash] as const;
    }),
  );
}

/** The kept hub folder whose two binaries hash to their pins, as the maintainer's install script selects it. */
function qualifiedHub(repoRoot: string, pins: ReadonlyMap<string, string>): string {
  const kept = join(repoRoot, HUB_KEPT);
  const folder = (existsSync(kept) ? readdirSync(kept) : []).map((name) => join(kept, name)).find((dir) =>
    HUB.every((b) => {
      const file = join(dir, `splice-mcp-${b}`);
      return existsSync(file) && pins.get(`splice-mcp-${b}`) === sha256(file);
    }),
  );
  if (!folder) throw new Refusal(`release beta: no kept hub pair under ${kept} hashes to ${PINS}`);
  return folder;
}

function provenanceSection(sha: string, version: string): string {
  return [
    "",
    `## This build: v${version}`,
    "",
    `Built locally from ${sha} on main without GitHub attestation, not by release.yml. The tag v${version}`,
    `points at that commit. The build ran \`bun tools/release beta ${version}\` in a throwaway tree, which appended`,
    "this section before building, so the jar embeds it. No Sigstore attestation exists for these assets.",
    `Each asset is bound to the release by sha256sums.txt and served from ${SITE}/v${version}/.`,
    "",
  ].join("\n");
}

/** Validate the version's CHANGELOG section exists before building. */
function checkNotes(changelog: string, version: string): void {
  const section = releaseNotes(changelog, version);
  if (section instanceof Error) throw new Refusal(`release beta: on main, ${section.message}`);
}

/** Whether origin has [tag]. `git ls-remote --exit-code` says 2 when it does not; any other failure is no answer. */
function isTagged(tag: string, repoRoot: string): boolean {
  const asked = Bun.spawnSync(["git", "ls-remote", "--exit-code", "--tags", "origin", `refs/tags/${tag}`], { cwd: repoRoot, stdout: "ignore", stderr: "pipe" });
  if (asked.exitCode === 0) return true;
  if (asked.exitCode === 2) return false;
  throw new Refusal(`release beta: origin did not say whether it has the tag ${tag}\n${asked.stderr.toString().trimEnd()}`);
}

/** Whether this checkout has [tag] already, at [commit]. A tag of its own at another commit would fail after publishing. */
function hasLocalTag(tag: string, commit: string, repoRoot: string): boolean {
  const at = run(["git", "for-each-ref", "--format=%(objectname)", `refs/tags/${tag}`], repoRoot);
  if (at !== "" && at !== commit) {
    throw new Refusal(`release beta: this checkout's own tag ${tag} is at ${at}, not at ${commit}; \`git tag -d ${tag}\` removes it, then run this again`);
  }
  return at !== "";
}

function pushTag(tag: string, commit: string, repoRoot: string): void {
  if (!hasLocalTag(tag, commit, repoRoot)) run(["git", "tag", tag, commit], repoRoot);
  run(["git", "push", "origin", `refs/tags/${tag}`], repoRoot);
}

/** The commit the published [tag] was built from, as provenanceSection wrote it into the release. */
async function publishedCommit(tag: string, repoRoot: string): Promise<string> {
  const reply = await fetch(`${SITE}/${tag}/PROVENANCE.md`);
  const built = reply.ok ? /^Built locally from ([0-9a-f]{9,40}) on main /m.exec(await reply.text())?.[1] : undefined;
  if (!built) {
    throw new Refusal(
      `release beta: ${tag} is live on ${SITE} without a tag on origin, and its PROVENANCE.md does not name the commit; ` +
        `\`git push origin <commit>:refs/tags/${tag}\` tags it`,
    );
  }
  return run(["git", "rev-parse", "--verify", `${built}^{commit}`], repoRoot);
}

export async function beta(argv: string[], repoRoot: string): Promise<number> {
  const [version, ...rest] = argv;
  if (!version || rest.length || !BETA.test(version)) {
    console.error(`usage: bun tools/release ${usage}`);
    return 2;
  }
  const tag = `v${version}`;
  let tree: string | undefined;
  try {
    const listedRes = await fetch(`${SITE}/releases.json`);
    const list = listedRes.ok ? ((await listedRes.json()) as { tag_name?: string }[]) : [];
    const isLive = Array.isArray(list) && list.some((entry) => entry.tag_name === tag);
    if (isTagged(tag, repoRoot)) {
      throw new Refusal(isLive ? `release beta: ${tag} is already published on ${SITE}` : `release beta: tag ${tag} already exists on origin`);
    }
    run(["git", "fetch", "origin", "main"], repoRoot);
    const sha = run(["git", "rev-parse", "FETCH_HEAD"], repoRoot);
    if (isLive) {
      const commit = await publishedCommit(tag, repoRoot);
      pushTag(tag, commit, repoRoot);
      console.log(`release beta: ${tag} was live on ${SITE}/${tag}/ without its tag; origin now has it at ${commit}, the commit it was built from`);
      return 0;
    }
    hasLocalTag(tag, sha, repoRoot);
    const short = sha.slice(0, 9);
    for (const [path, spell] of MARKERS) {
      if (!run(["git", "show", `${sha}:${path}`], repoRoot).split("\n").includes(spell(version))) {
        throw new Refusal(`release beta: origin/main (${short}) ${path} does not say ${version}`);
      }
    }
    checkNotes(run(["git", "show", `${sha}:CHANGELOG.md`], repoRoot), version);

    const pinned = parseHubPins(run(["git", "show", `${sha}:${PINS}`], repoRoot));
    const hub = qualifiedHub(repoRoot, pinned);
    tree = mkdtempSync(`/tmp/splice-beta-${version}-`);
    run(["git", "worktree", "add", "--detach", tree, sha], repoRoot);
    writeFileSync(join(tree, "docs/PROVENANCE.md"), readFileSync(join(tree, "docs/PROVENANCE.md"), "utf8") + provenanceSection(short, version));
    for (const b of HUB) {
      const dir = join(tree, HUB_STAGE, `${b}ReleaseExecutable`);
      mkdirSync(dir, { recursive: true });
      copyFileSync(join(hub, `splice-mcp-${b}`), join(dir, `splice-mcp-${b}.kexe`));
    }

    const archives = join(tree, "build", "release-seatd");
    run(["bun", "tools/release", "seatd", "fetch", archives], tree);
    const env = { ...Bun.env, SPLICE_RELEASE_TAG: tag, SPLICE_EXPECTED_VERSION: version, SPLICE_SEATD_ASSETS: archives };
    run(["bun", "tools/gate", "slot", `beta-${version}`, "--", ":app:shadowJar", ":app:stageRelease", ALL_PLATFORMS,
      ...HUB_LINK_EXCLUDES], tree, { env, quiet: false });
    run(["bun", "tools/release", "accept", "--with-seatd"], tree, { env, quiet: false });
    for (const b of HUB) {
      const got = sha256(join(tree, "dist", `splice-mcp-${b}`));
      if (pinned.get(`splice-mcp-${b}`) !== got) throw new Refusal(`release beta: dist/splice-mcp-${b} is ${got}, not its pin in ${PINS}`);
    }

    const published = await publishDist(join(tree, "dist"), version);
    if (published) throw new Refusal(`release beta: ${published.message}`);
    console.log(`release beta: ${tag} is live on ${SITE}/${tag}/`);
    pushTag(tag, sha, repoRoot);
    console.log(`release beta: jar ${sha256(join(tree, "dist/splice.jar"))}`);
    console.log(`release beta: install with: curl -fsSL ${SITE}/${tag}/install.sh | SPLICE_VERSION=${tag} bash`);
    run(["git", "worktree", "remove", "--force", tree], repoRoot);
    return 0;
  } catch (error) {
    if (!(error instanceof Refusal)) throw error;
    console.error(error.message);
    if (tree) console.error(`release beta: the build tree is kept at ${tree} for a look; \`git worktree remove --force ${tree}\` removes it`);
    return 1;
  }
}
