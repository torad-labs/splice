# Deleted tests: tools-hub-standin (1)

### tools/hub-standin/capture-peer.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the real fixture peer preserves raw outcomes and carried callback identity | **tests-its-own-stand-in**: It runs tools/hub-standin/counter.ts, a fixture MCP server, and asserts that fixture's own tool list, echoed arguments and canned error, so it never exercises capture.ts or any product code. |  |
