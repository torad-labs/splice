# Session tool-surface policy

Declare `tool_policy` per grant/session through [Gym enrollment or `splice gym supervise`](gym-requests-v1.md).
There is no head-level `splice.toml` setting. Omitting the policy preserves the existing
tool surface, transcript and evidence schema. An empty object opts into policy evidence
with the defaults below.

```json
{
  "allow_tools": ["Read", "mcp__playwright__browser_*"],
  "deny_tools": ["mcp__playwright__browser_evaluate"],
  "strip_disallowed_from_request": true,
  "max_tool_result_bytes": 8192,
  "compact_tool_results": false,
  "disallowed_call_mode": "refuse"
}
```

## Rules and identity

The policy must be a JSON object. All six keys are optional. Reject unknown or duplicate
keys, invalid types and invalid values; never fall back to unrestricted access on a bad policy.

* `allow_tools`: absent or `null` allows any name not denied. **`[]` allows nothing.**
  A nonempty array requires a match. `deny_tools` defaults to `[]` and always wins.
* Each array accepts up to 512 nonblank strings of at most 256 UTF-16 code units each,
  without control characters or invalid Unicode. Match the full name, case-sensitively.
  `*` matches zero or more code units, `?` one; everything else is literal.
* For MCP use `mcp__<server>__<tool>`, not the bare tool. The MCP front checks both the
  raw qualified name and the Claude Code spelling. In each part, non-ASCII or other
  characters outside `[A-Za-z0-9_-]` become underscores. Parts starting with `claude.ai `
  also collapse repeated underscores and trim edge underscores.
* `tool_policy_digest` is lowercase hex SHA-256 over compact UTF-8 JSON in the field order
  shown above. Apply defaults, omit an unset byte cap, retain a null allowlist, and sort
  each non-null list by UTF-16 code units after removing duplicates. No other glob
  simplification or whitespace normalization enters the digest.

A supported enrollment installs a binding for the daemon epoch, not a credential or
sandbox. Unsupported probes install no binding and report no policy digest. Messages heads and the door (including Antigravity) use the session from
`metadata.user_id` or `x-claude-code-session-id`; conflicting bound identities fail.
Native Chat uses `x-splice-session-id`, `x-splice-launch-owner` and the authenticated key,
person and command. Keep these identities on every request. Gym proof and correlation
control model observation, **not** enforcement. Closing or revoking observation does not
unbind the session. Use a fresh session for a new policy.

## Requests and answers

By default, `strip_disallowed_from_request: true` removes denied declarations before
provider translation, including legacy Chat functions. Setting it to false keeps client
declarations but does **not** authorize calls. With `strip_disallowed_from_request: false`,
provider-executed tools such as `web_search` and `code_execution` can run upstream before
response gating hides their blocks. Keep the default `true` to prevent those calls upstream.

When an allowlist is present (even `[]`) or a denylist is nonempty, Messages returns HTTP 400
before dispatch for nonempty or malformed `mcp_servers` (only absent, `null` or `[]` pass)
or any `mcp_toolset` declaration. Anthropic expands these connectors server-side, so Splice
cannot filter individual tool names in advance. This refusal applies even with stripping off.

A forced denied `tool_choice` or
`function_call`, or `any`/`required` with no allowed tool, returns HTTP 400. Harness and
mode offers and dispatch are checked too. Code Mode requires permission for its bridges
and the resolved tool catalog.

**No transcript shrinking by default.** Only opt-in settings change result text in
Messages `tool_result` or Chat `role:"tool"`. `compact_tool_results: true` normalizes CRLF,
removes trailing spaces and tabs, collapses runs of four or more spaces/tabs to one space
and keeps at most two consecutive newlines. `max_tool_result_bytes` (integer 1–16777216,
unset by default) then caps UTF-8 text per result across text parts. Truncation respects
code-point boundaries and includes the omission notice within the budget. Ordinary
prompts, IDs, metadata and opaque media do not consume this budget.

Denied model calls never become executable client blocks, including in streams:

* `disallowed_call_mode: "refuse"` (default) fails the answer. Collected Messages returns
  HTTP 400 and native Chat 403. A stream already started reports an in-band failure.
* `"return_tool_error"` lets a Messages provider correct an entirely withheld, replayable
  answer via synthetic error results, absorbing at most two rounds before refusal.
  Mixed or non-replayable successful answers, direct Antigravity and native Chat surface
  `[tool_policy_error]` text instead of the denied calls. Allowed calls can remain.

## JVM MCP front

On `/mcp/{name}`, `/mcp/compact/{name}` and peer MCP, a Messages session ID or native
session ID plus launch owner selects the policy per request. Peer lookup also uses the
authenticated peer's registered session. `Mcp-Session-Id` identifies a transport only.
`tools/list` filters the caller's view without changing the shared raw cache. Compact
projections are separated by policy digest. Denied `tools/call` targets, including those
inside compact `call_tool` and `describe_tool`, return JSON-RPC error `-32003` regardless
of model response mode. A missing, blank or non-string name is invalid params (`-32602`),
not a counted denial. The standalone native `mcp-hub` binary is not covered by these
JVM route checks.
