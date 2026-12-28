# Deleted tests: github-scripts (1)

### .github/scripts/triage/similarity.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| round3 is Python's round(x, 3): half to even on a tie | **duplicate**: Its 0.8125 tie-to-even case fails for the same round-half-up mistake that the 0.0625 to 0.062 tie in the other round3 test catches, so it adds nothing. | similarity.test.ts > round3 rounds the double's exact value, so 0.8075 (a hair under the tie) is 0.807 and a true tie is even |
