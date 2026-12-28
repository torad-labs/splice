# Deleted tests: integrations-daemon-client (2)

### integrations/daemon-client/src/test/kotlin/splice/daemonclient/DaemonHealthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a listener already answering the expected version is Up at once | **duplicate**: Its only assertion is that an always-answering listener returns Up, which the partway-answer test also asserts with the same waitForBoundDaemon call and a longer budget. | DaemonHealthTest.kt > a listener that starts answering partway through the wait is found, short of the budget |

### integrations/daemon-client/src/test/kotlin/splice/daemonclient/HealthProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a splice health answer is up, with what it said | **duplicate**: DaemonProbe.healthView is healthProbe filtered to Up, so the health-view test already asserts the same version string from the same listener. | HealthProbeTest.kt > health view keeps its contract, a view when up and null otherwise |
