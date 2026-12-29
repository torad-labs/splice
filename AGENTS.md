# Splice contracts

Keep the Kotlin structural rules, behavioral suites and byte-exact migration fixtures intact. For changes to discovery, state paths, API routes, config precedence, authentication, Desktop or compaction, use the corresponding [gateway contract](docs/specs/gateway-contracts.md).

## Responses

- Reasoning replay defaults on but remains configurable; mirror_reasoning defaults off. Preserve provider order, encrypted server history and legacy replay compatibility. Both stream and non-stream use the single Mirror.mirrorInto implementation via StreamHonesty.mirrorGated on clean turns. Use willMirror for the empty-turn decision too. ReasoningThresholds: mirror 20, promote 40.
- SseEmitter alone writes message_stop, message_delta and end_turn. Use emitTerminal for clean completion, emitError for failure or truncation, abandon for a disconnected client. CollectingTerminal uses the same TerminalEnvelope. Never invent a clean ending, summary or text.
- Detect compaction by the positive summarizer marker alone. Change compactMarkers and its fixture together. Keep model, effort, tools, code-mode declaration and prefix stable across compaction. No transcript shrinking or retrying an overflow in Splice, except agy's opening prompt after a compaction ([why](docs/specs/desktop-antigravity.md)). Preserve the client's distinct overflow responses.

## Gateway

- Terminal and Desktop use one model catalog and separate keys. Preserve exact IDs, supplied metadata, reasoning options, discovery prefix, state filenames, head config directories, ports and health version. Resolve the state root with StatePaths. Keep launch overlays free of credentials. Preserve user-owned files.
- Install and restart Splice at any time, without asking or waiting for tests, turns or a quiet moment. `splice restart` starts the next daemon beside the running one, the retiring daemon drains active replies including Gemini Chat within the configured handover deadline. Clients resend turns that had not started answering. A paused tool exchange can require recovery on the new daemon.
- Respect each setting's live or restart disposition and per-head overrides. Use the shared ConfigService and HeadLifecycle. Preserve all route and authentication boundaries. Verify gateway changes with a successful operation on the affected machine and profile, not just the local config or picker.

## Releases: Cloudflare first

A release is a promotion from upstream `main` to upstream `prod` **by merge commit**, not a GitHub Release.
Follow [Releasing](.github/CONTRIBUTING.md#releasing). The prod workflow publishes the accepted artifacts to
Cloudflare R2. Before announcing a release or creating a GitHub mirror, verify the version in
`https://splice.torad.ai/download/releases.json`, the installer’s `/download/latest/` checksums and launcher
against the versioned download, and the tag against the promoted commit. A GitHub-only release does not
update the installer or `splice upgrade`. Never substitute it if promotion fails.

## Landing

Use short-lived branches off main. PR titles and squash subjects use an allowed Conventional Commit type (tools/gate/src/lib/conventional.ts). Read the actual result, not a filtered pipe. Never weaken a wall or fixture to pass. See .github/CONTRIBUTING.md for commands and release responsibilities. Maintainers cut releases.

To land a pull request: `gh pr merge <pr> --squash --auto --match-head-commit <sha>`, with the commit you last pushed. GitHub merges it by itself once the required checks have passed on it; `gate` covers everything `ci` ran, the Docker journeys included. Nothing has landed when the command returns. A push after it lands too, once its checks pass; `gh pr merge <pr> --disable-auto` calls it off.

- Quick check, while working: `rig-check` on the maintainers' machines. It runs the tests of the modules the change touches on a free machine, and answers at once when any session already checked the same content. Run it once when the change is ready, and again only after a fix.
- Real Gemini check, after installing a change to `integrations/providers/antigravity` or the Desktop door: `bun tools/probes/gemini-live.ts`. It asks the running Splice for real replies through the real `agy`, in under a minute. A unit test with a fake `agy` proves nothing about what `agy` does.
- Two walls run in `bun tools/gate rules`. `bun tools/gate tests` rejects a new test that asserts nothing, expects back only what it handed over, counts calls on its own stand-in, or never enters the product by HTTP, a socket, a process or a command. `bun tools/gate dead-ends` rejects a new message that refuses or hands the work back; one that names the `--flag` which does it anyway passes. `--list` names the older ones. A file may never have more of them than its baseline, or than the commit your change starts from; having fewer asks for nothing. Never add to the baselines. Where a runner is named, `rules` and `tests` judge the files you changed; `--all` reads the whole tree on the runner.
- Full check, once per change: the pull request's CI, on every push. It runs everything the change reaches, and `main` then runs the whole repository. Nobody runs the whole suite by hand, here or through `rig run`. The pre-push hook checks publication policy, not the build.
