# Deleted tests: tools-e2e (13)

### tools/e2e/docker/upgrade_064.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the same follow-up gets a different upstream answer only with this run's prior turn | **tests-its-own-stand-in**: It asserts the answers of historyReply, the harness's own upstream fake in upgrade_064.ts, not any gateway behaviour a user could see. | upgrade_064.test.ts > the modern receipt reports exact files and observations, not raw shell output |

### tools/e2e/test/code-mode-guidance-fixtures.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| GUIDANCE_DEFS equals the frozen ast.walk golden | **duplicate**: Whole-object equality to the golden repeats the per-path golden comparison in the next test, and the run measured it redundant. | code-mode-guidance-fixtures.test.ts > code-mode guidance fixture scan > every Python fixture in FILES has a scan entry and no extra entries exist |

### tools/e2e/test/code-mode-guidance.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| base instructions behind the head's prompt have moved | **duplicate**: The same developer-instruction duplicate-or-moved refusal is asserted by the copied-guidance test, and the run measured this one redundant. | code-mode-guidance.test.ts > guidance copied into the head's item is a duplicate |

### tools/e2e/test/matrix-wire.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| chat recall recognizes only previous user content, not a marker in a reply or metadata | **tests-its-own-stand-in**: Posts straight to the in-cell mock's /chat endpoint and checks recall logic that lives in src/matrix/in-cell-mocks.ts (line 150); no product code is exercised. |  |
| both translated dialects signal an expired hold without issuing a success terminal | **tests-its-own-stand-in**: Hits the mock's /chat and /responses endpoints directly and asserts the mock's own 'mock stream hold expired' error text; no gateway translation runs. |  |
| release aliases share pinned sums; previous, invalid and distinct candidate assets stay separate | **tests-its-own-stand-in**: Asserts sha256sums that in-cell-mocks.ts releaseRoutes computes from its own fake assets; the only product-facing check is the mock's own bookkeeping. |  |

### tools/e2e/test/oracle-standing-prompt.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the ledger pins the standing prompt splice ships, by the bytes a request carries | **duplicate**: MEASURED-REDUNDANT; a wrong ledger sha already turns the leading-shipped-prompt test red, since that item would no longer be sanctioned. | oracle-standing-prompt.test.ts > a request that leads with the shipped standing prompt grades as the recording |

### tools/e2e/test/pict-generator.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| covers 100% of legal 2-way pairs across Splice's 5 convention axes deterministically | **duplicate**: Coverage is already enforced at runtime and in the convention-matrix suite; the remaining in-process determinism and 20-28 row band check nothing a user would notice. | convention-matrix.test.ts beforeAll verifyPairwiseCoverage gate, and matrix.ts runtime verifyPairwiseCoverage |

### tools/e2e/test/published-recut.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| pre-pin rehearsal (synthetic builds, not release evidence): same-version recut, repeat, roll back | **duplicate**: MEASURED-REDUNDANT; it runs the same recut() flow on synthetic bundles, and the release test covers the same path. | published-recut.test.ts > published 0.7.0 to recut, then repeat and roll back |

### tools/e2e/test/python-compat-json.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| native JSON.parse/stringify differs on the same inputs | **tests-framework**: Asserts JavaScript's own JSON.parse/stringify key order and number rounding, never calling a Splice function; it is MEASURED-REDUNDANT with the golden dumps cases. |  |
| floatRepr follows repr(float) | **duplicate**: floatRepr's exponent and -0.0 spellings are already asserted byte for byte by the number_forms_and_big_int golden dumps case, which runs through floatRepr. | python-compat-json.test.ts > python-json golden parity > dumps/loads: number_forms_and_big_int |

### tools/e2e/test/signin-isolation.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| an early exit removes the private home without echoing child logs | **duplicate**: The signin command test also drives an early daemon exit, checking homes are removed and child output never leaks. The exact error text would go unnoticed. | signin-isolation.test.ts > sign-in isolates both cases and keeps startup output private |

### tools/e2e/test/signin-report.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a refusal that repeats the provider's response fails | **duplicate**: The judge requires the exact refusal sentence; the same outcome() check is exercised by the expiry case. The provider-words loop is redundant behind it. | signin-report.test.ts > an expiry the card does not say in splice's words fails |
