# Splice contracts

Keep the Kotlin structural rules, behavioral suites and byte-exact migration fixtures intact. For changes to discovery, state paths, API routes, config precedence, authentication, Desktop or compaction, use the corresponding [gateway contract](docs/specs/gateway-contracts.md).

## Responses

- Reasoning replay defaults on but remains configurable; mirror_reasoning defaults off. Preserve provider order, encrypted server history and legacy replay compatibility. Both stream and non-stream use the single Mirror.mirrorInto implementation via StreamHonesty.mirrorGated on clean turns. Use willMirror for the empty-turn decision too. ReasoningThresholds: mirror 20, promote 40.
- SseEmitter alone writes message_stop, message_delta and end_turn. Use emitTerminal for clean completion, emitError for failure or truncation, abandon for a disconnected client. CollectingTerminal uses the same TerminalEnvelope. Never invent a clean ending, summary or text.
- Detect compaction by the positive summarizer marker alone. Change compactMarkers and its fixture together. Keep model, effort, tools, code-mode declaration and prefix stable across compaction. No transcript shrinking or retrying an overflow in Splice. Preserve the client's distinct overflow responses.

## Gateway

- Terminal and Desktop use one model catalog and separate keys. Preserve exact IDs, supplied metadata, reasoning options, discovery prefix, state filenames, head config directories, ports and health version. Resolve the state root with StatePaths. Keep launch overlays free of credentials. Preserve user-owned files.
- Respect each setting's live or restart disposition and per-head overrides. Use the shared ConfigService and HeadLifecycle. Preserve all route and authentication boundaries. Verify gateway changes with a successful operation on the affected machine and profile, not just the local config or picker.

## Landing

Use short-lived branches off main. PR titles and squash subjects use an allowed Conventional Commit type (tools/gate/src/lib/conventional.ts). The pre-push gate covers Kotlin, Node, release and OSS checks; the full Gradle check runs under JDK 21. Read the actual result, not a filtered pipe. Never weaken a wall or fixture to pass. See .github/CONTRIBUTING.md for commands and release responsibilities. Maintainers cut releases.
