# Deleted tests: tools-instrumentation-bench (1)

### tools/instrumentation-bench/compare.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the pair is concurrent, steady and bounded even at the scripted maximum request rate | **restates-source**: Asserts literal manifest fields (steady stage, repetitions >=5, evidence settle >5000) and a request-budget sum computed from the same gatewayManifest output; it checks its own generator constants, not behaviour a user would see. |  |
