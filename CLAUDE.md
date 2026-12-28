# Working on Splice

Use [AGENTS.md](AGENTS.md) for gateway and wire contracts, checks and landing. Run long checks in the background. The write hooks enforce the rules and no-Python boundary; repo tooling is Bun/TypeScript.

## Code

- Install and restart Splice at any time, without asking or waiting for tests, turns or a quiet moment. `splice restart` starts the next daemon beside the running one, the retiring daemon drains active replies including Gemini Chat within the configured handover deadline. Clients resend turns that had not started answering. A paused tool exchange can require recovery on the new daemon.
- Keep provider facts in provider modules, shared dispatch minimal, head state isolated. Resume across heads only by explicit copy with the model rewritten. Reuse the schema, define a new dialect/auth grammar, or adapt through quirks.
- Handle known errors specifically and unknown ones with bounded retries and truthful messages. Silence is not failure; re-anchor only a dead path. Never boot past a config finding or silently repair one. Cross-head fallback is a product decision. Responses WebSocket stays off unless the user enables it.
- Keep model discovery and Desktop on one catalog. Fill only missing metadata. When changing the picker, verify applied settings after a complete relaunch; see [gateway contracts](docs/specs/gateway-contracts.md) and DoorPickerRowsTest.
- Kotlin production sources: no new top-level functions or companion objects. Top-level const val is allowed. Follow quality/rules/kotlin. No detekt or ast-grep suppressions; preserve the LongParameterList exception for @Serializable external shapes.

Test what users see or routes return, not internals or call counts. Change tests with intentional behavior changes and explain why. Time real workloads for speed claims.

For console UI inspect screenshots of each affected page in both themes at 1440px and 3400–3800px on the stated build. Check clipping, spacing, clarity, controls and labels; correct misleading numbers and attach the evidence to the PR.
