# Deleted tests: integrations-observability (2)

### integrations/observability/src/test/kotlin/splice/observability/aggregate/PerfClientBoundaryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| successful opening frame records first client byte while meaningful content remains unknown | **duplicate**: Its only claim, that the first client byte is recorded and content stays unknown, is asserted through real flushes in DeliveryObservationTest (client-byte sum 15.0). | DeliveryObservationTest.kt > heartbeat flush is a byte but meaningful content begins with actual reasoning text and tool flushes |

### integrations/observability/src/test/kotlin/splice/observability/aggregate/PerfRecorderBehaviorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| attempts outlive client request while duplicate attempt terminals remain idempotent | **duplicate**: attempts_live staying at 1 after the client request finishes and the duplicate-terminal no-op are both asserted by PerfAttemptBehaviorTest, so this test adds nothing. | PerfAttemptBehaviorTest.kt > attempt identity and duration remain independent after client completion |
