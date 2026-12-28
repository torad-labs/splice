# Deleted tests: quality-architecture (1)

### quality/architecture/src/test/kotlin/splice/quality/NoSwallowedExceptionLawTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| quality modules have zero swallowed exceptions or Cancellables discard calls | **duplicate**: Its only assertion, that quality-module Kotlin has no swallowed exceptions, is already made by the whole-repo scan in the next test, which covers the same files with the same scanner. | NoSwallowedExceptionLawTest.kt > NoSwallowedExceptionLawTest > no Kotlin file in the repository swallows an exception or calls Cancellables discard |
