# Deleted tests: modes-templateapp (1)

### modes/templateapp/src/test/kotlin/splice/modes/templateapp/TemplateAppModeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| it gives no content of its own for a resource, since its page is a file | **cannot-fail**: It asserts the api base class default of null from Mode.kt; templateapp overrides no resource, so no change in the mode's code can turn it red. |  |
