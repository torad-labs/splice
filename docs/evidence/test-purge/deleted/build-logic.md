# Deleted tests: build-logic (3)

### build-logic/src/test/kotlin/splice/discovery/TestDiscoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| fully qualified repeated methods cannot disappear from discovery | **duplicate**: Qualified RepeatedTest uses the same single optional-prefix regex alternation as the qualified ParameterizedTest test, so the same regex break fails both. | TestDiscoveryTest > fully qualified parameterized methods cannot disappear from discovery |
| a compliant tree is green | **duplicate**: A plain green in-memory audit of one class and one method is already asserted green by the File-based boring case, which runs the same audit. | TestDiscoveryTest > the boring case - one class one Test method, discovered is green and undiscovered is red by name |
| summaryLine sums classes declared and observed | **restates-source**: Asserts the exact summary label text and a one-class two-method count, going red only when the label string is edited on purpose. |  |
