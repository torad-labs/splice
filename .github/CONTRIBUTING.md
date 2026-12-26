# Contributing to splice

## Prerequisites

- Zig 0.15.2 for the four seatd exchange libraries. The build fetches a checksum-pinned compiler if needed; installed Splice needs no compiler.
- Node 24
- JDK 21, anywhere Gradle's toolchain detection looks (`~/.jdks`, `~/.gradle/jdks`, `~/.sdkman`, `~/.asdf`,
  `~/Library/Java/JavaVirtualMachines` where IntelliJ downloads on macOS, `/usr/lib/jvm` and `/usr/lib64/jvm`, `/usr/java`,
  `/usr/local/java`, `/opt/java`, and `/Library/Java/JavaVirtualMachines`, where `brew install --cask temurin@21` puts it;
  `GRADLE_USER_HOME`, `SDKMAN_CANDIDATES_DIR` and `ASDF_DATA_DIR` move those folders as they do for Gradle), on your PATH, or
  named in `~/.gradle/gradle.properties` as
  `org.gradle.java.installations.paths=/path/to/jdk-21`. The gate also searches `~/jdks`, but a plain `./gradlew` sees a JDK
  kept there only through that pin. A JRE 21 is not enough: the build and the gate need `bin/javac` beside `bin/java`.
  Your default `java` may be newer: the build compiles and tests on the 21 (`jvmToolchain(21)`), and the gate, the hooks'
  linters and the release launcher resolve the same 21 by themselves; `bun tools/gate run --java-home-only` prints which one.
- Bun 1.4.2 (the `packageManager` pin in package.json; the gate's Bun legs and the arch tests spawn it)

## The gates

Push the feature branch and open a PR. The push checks publication policy, not build success.
Required PR CI checks the merge candidate. For local feedback on your committed diff, run
`bun tools/gate run --since origin/main`. The commands below are for focused diagnosis or a full rehearsal, not a checklist to repeat before pushing:

```bash
bun install --frozen-lockfile
npm run gate              # the complete local/CI gate
npm run gate:rules        # ast-grep walls, rule routing, config guard, coverage proof
npm run test:hooks        # the write-time wall hook's red-green arms
bun test tools/gate           # the gate CLI's own red-green arms
./gradlew check              # module-law + detekt + konsist + unit tests (Kotlin gateway)
bun tools/gate audit         # the dependency audit
bun tools/release verify     # the release rehearsal: stage, accept, the launcher against the shim
```

`npm run gate` (`bun tools/gate run`: the Gradle ladder of tools/gate/config/ladder.json, then the release rehearsal) runs the complete list: Gradle module-law/detekt/tests,
ast-grep walls, hook tests, config guard, the dependency audit, the release-readiness law, and the staged
release acceptance. The individual commands are listed only so a contributor can run one in
isolation while iterating. The Gradle build is rooted at the repository root with its own
JDK 21 toolchain; its modules live under `core/`, `integrations/`, `features/`, `app/`,
and `quality/`, as mapped in `settings.gradle.kts`.

`docs/local-runs.md` says what each heavy local run (the pre-push gate's legs, the Gradle and Kotlin daemons, the
test suites and an install build) works on, the memory it reached on a real run, and why.

A green *diff* is not the bar — a green *merge* is.

## Walls doctrine

Write-time policy (ast-grep rules) and the commit gate run the SAME checker twice — read
`quality/rules/README.md` for the full rule inventory and authoring doctrine before adding or
changing a rule.

## PR title

The org-injected PR-title gate (check name `title`) enforces Conventional Commits on the **PR
title**. A PR lands on `main` as one squashed commit, because `main` requires a linear history, and
GitHub takes that commit's subject from the PR title or from a branch commit. This repo used
to ship `.github/workflows/pr-title.yml`; that workflow is deleted. The allowed types live once,
in `tools/gate/src/lib/conventional.ts`, mirroring the org gate. A second copy is how two types the org gate
rejects survived here after that deletion.

Check a title before opening the PR, the same way the PR template tells you to:

    bun tools/gate title "feat(scope): subject"

Scope is optional: `fix(walls): …`. Anything else fails the org check, which is a required check,
so the PR cannot merge.

**That file is the whole vocabulary.** Inventing a type that reads well — `harden(walls):`,
`verify(x):` — fails the check.

**Use an allowed type in every commit subject as well.** The complete gate checks HEAD's subject
against the same vocabulary when it runs locally. The squash can take its subject from either source,
so a branch commit with a type the vocabulary rejects can reach `main` even when the PR title passed.

## Working and landing a change

1. Work on a short-lived branch off `main`, in your fork or in this repository if you have write
   access. Give every commit subject an allowed type (see "PR title" above).
2. Open a pull request to `main`. The required checks are `gate`, `codeql-java-kotlin`,
   `codeql-javascript-typescript` and `dependency-review`. A local gate run is feedback, not the
   verdict: the `gate` job must pass on the head being landed. Fix a red check forward with another
   commit.
3. Pull requests land as a squash merge: `main` requires a linear history, which rules out a merge
   commit. Delete the branch once it has merged.

`main` reaches `prod` as described under [Releasing](#releasing).

## No CLA

Contributions are made under the project's [MIT license](../LICENSE) — MIT in, MIT out. No
contributor license agreement is required.

## Versioning

SemVer, currently pre-1.0 (`0.x`) — breaking changes may land on a minor bump until 1.0.0.
The root `package.json` version field is the build's version: Gradle reads it for every module, and the release
gate refuses a tag that is not `v` plus it. It moves in the version bump with the other two sites (Releasing, step 1).

### What compatibility means here

splice ships as an **application** — one shadow jar plus a launcher — and publishes no artifact
to any registry. The Kotlin `public` surface exists for the internal module graph (`:core`,
`:upstream`, the dialects), not for external compiled consumers, so changes to public
data-class shapes (constructor arity, `copy`/`componentN` signatures) are **not** treated as
breaking. Review findings about JVM ABI drift on these types have this standing answer: nothing
outside this repository links against them.

The contracts that ARE stable, and gated as such: the `/v1` Anthropic wire surface (frozen
migration oracle), the `/api/*` payload shapes (`WebuiContractTest`), the state-file names
(`StatePaths` header), and the TOML config keys. Break one of those and a test must move with it.

## Releasing

The `prod` branch is the release line, and **merging the `main -> prod` PR publishes the release directly to `splice.torad.ai/download` (Cloudflare R2)**. The workflow creates a git tag, not a GitHub Release; `install.sh` and `splice upgrade` read directly from `splice.torad.ai/download`:

1. Land a version-bump PR on `main` (all three sites move together: `Versions.kt`
   `GATEWAY_VERSION`, `app/src/main/dist/bin/splice-launch` `SPLICE_GATEWAY_VERSION`, `package.json`), with
   the `CHANGELOG.md` cut for the release: a `## splice vX.Y.Z: theme - date` section. The gate
   fails a bump without one (`tools/release/test/changelog.test.ts`).
2. Open the promotion PR, base `prod`, head `main` — in the UI, or `npm run promote` which
   opens the same PR after a courtesy version preflight. `promotion-check` fails the PR before
   merge if the promoted version is already published on `splice.torad.ai/download` or tagged.
3. **Merge it with a merge commit** (never squash: squashing collapses main's promoted history
   into one alien commit on prod; `prod` has no linear-history rule, so GitHub allows it). The
   resulting push fires `release.yml` on `prod`: full gate, build, `release accept`, SLSA attestations,
   direct upload of every verified file + `releases.json` to Cloudflare R2 (`splice-releases` bucket)
   via the `prod`-only GitHub Environment, live download verification, and creation of the `vX.Y.Z`
   git tag at the exact gated commit. The version is derived from the promoted code, so the tag can
   never disagree with what shipped.
   `release accept` also runs the end-to-end provider sign-in check (`bun tools/e2e signin`) over the
   accepted jar before installation rehearsal, so any broken sign-in fails both `release.yml` and
   `bun tools/release beta`. Run it alone with `bun tools/e2e signin [--kind <kind>] [--jar <path>]`,
   or run a local install gated by the same check with `bun tools/release local [--jar <path>]`. The check
   starts a browser and a daemon per provider, several minutes of load, so on a machine someone is using run it
   elsewhere with `--json <file>` and install with `--signin-report <file>`: the report has to be about that very
   jar and show every provider passing. That machine needs Chromium (`bunx --bun --no-install playwright install
   --only-shell chromium`, or a Chrome named in `SCREEN_REVIEW_BROWSER`) and cores to spare: each sign-in waits
   seconds, not minutes, for its daemon and page.

4. Verify the installer path before any GitHub Release: check the stable entry in
   `https://splice.torad.ai/download/releases.json`, compare `/download/latest/sha256sums.txt` to
   `/download/vX.Y.Z/sha256sums.txt`, verify the latest launcher against that manifest and check its version.
   Confirm the tag points to the promoted commit. Only then, if requested, mirror the release on GitHub
   from that existing tag and the accepted Cloudflare files. A GitHub Release alone never updates the installer.

### Betas

A beta (`X.Y.Z-beta.N`) is cut from `origin/main` on the maintainer's machine, outside `release.yml`:
`bun tools/release beta X.Y.Z-beta.N`. It needs the same three-site version bump and `CHANGELOG.md`
section on `main` first, builds the jar and bundle in a throwaway tree under `/tmp`, runs `release accept`,
publishes the files on `splice.torad.ai/download`, and pushes the `vX.Y.Z-beta.N` git tag.
