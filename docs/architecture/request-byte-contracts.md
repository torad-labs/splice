# Request-byte contracts

## What the offline tests compare

Each dialect parses a fixed client turn, builds a request and compares
`RoundBody.Tree(req).bytes()` with the **raw bytes** of a committed file. This is the compact
UTF-8 JSON body produced by [RoundBody](../../integrations/upstream/src/main/kotlin/splice/upstream/RoundBody.kt)
through [JsonWire](../../core/src/main/kotlin/splice/core/util/JsonWire.kt), before any transport
compression. Neither side is trimmed, parsed back into JSON or pretty-printed for comparison.
A reordered field, a different escape spelling or a trailing newline fails even if the JSON values
are equal.

| Test | Expected request bodies |
|---|---|
| `ChatContractTest` | [Chat](../../integrations/dialects/openai-chat/src/test/resources/contract/chat-canonical.json) |
| `ResponsesContractTest` | [Responses](../../integrations/dialects/openai-responses/src/test/resources/contract/responses-canonical.json), [Codex profile](../../integrations/dialects/openai-responses/src/test/resources/contract/responses-codex-profile.json), [tool search](../../integrations/dialects/openai-responses/src/test/resources/contract/responses-tool-search.json) |
| `PassthroughContractTest` | [Passthrough](../../integrations/dialects/anthropic/src/test/resources/contract/passthrough-canonical.json), [Unicode and escapes](../../integrations/dialects/anthropic/src/test/resources/contract/passthrough-utf8.json) |

The five original expectations come from the fixtures at `94a34ffa66`, with only JSON whitespace
**outside strings** removed. Field order, scalar spellings, the cache key and the embedded tool
descriptions are unchanged. The separate passthrough case expects literal UTF-8 for accented text,
Japanese and an emoji, JSON escapes for quotes, backslashes and controls, and two spaces inside
the message.

The tests never create or update files. For an intentional change, edit the expected bytes from
the request contract, review the difference against the old file, then run the affected test.
Keep the file free of a final newline unless the request itself ends with one.
`ArchitectureLawsTest` checks for a fixture and a contract test in each request-builder module;
the tests themselves enforce byte equality.

## What a live receipt proves

These tests make no network call. They do not check headers, compression, interceptor changes or
whether a provider accepted the body. A successful tier-1 probe in
[`e2e heads`](../../tools/e2e/src/commands/heads.ts) records the head, model, HTTP status and time in
`tools/e2e/receipts/<head>.json`. It sets `contract_bound: false`: a client-side 200 is **not**
evidence that a provider accepted any particular golden.

[TurnTrace](../../features/turns/src/main/kotlin/splice/head/wire/TurnTrace.kt) records
`request.bodySha256` for the full UTF-8 body before truncating trace text. Binding a receipt would
require identifying the successful upstream attempt for that fixture and comparing its full-body
digest with the golden's SHA-256. The probe does not make that association or enforce a digest
match.
