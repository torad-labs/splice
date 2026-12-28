# Deleted tests: tools-probes (1)

### tools/probes/restart-drain-read.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| restarted turns are split by when they arrived and whether the budget cut them, and empty retries are summed | **duplicate**: Same fixture and call; the report test asserts the same counts, retries and partial flag through the totals and claude-splice lines. | restart-drain-read.test.ts > the report names counts and carries no row, id or body |
