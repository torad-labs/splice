# Deleted tests: features-usage (57)

### features/usage/src/test/kotlin/splice/usage/DollarFigureBasisTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| splice's own figure renders on the status line | **duplicate**: It only checks that some dollar figure matches a regex on the status line, which SessionCostTest's exact-figure segment tests already prove more strictly. | SessionCostTest.kt > the segment shows splice's number, not the client's Anthropic-priced one |

### features/usage/src/test/kotlin/splice/usage/alerts/AlertRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a webhook that refuses the connection is named without its path | **duplicate**: WebhookFailure.of names every exception class the same way, so the refused-connection case adds no path-leak check the timeout test does not already make. | AlertRoutesTest.kt > a webhook that never answers is named a timeout without its path |

### features/usage/src/test/kotlin/splice/usage/budgets/BudgetEnforcementTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| cached input bills at the read rate, and a turn with no rate card is not counted but is named | **duplicate**: Its cache-read pricing is already asserted by TurnBillTest, and its no-rate-card naming duplicates BudgetEnforcementTest's warn and list-price tests in the same file. | TurnBillTest.kt |

### features/usage/src/test/kotlin/splice/usage/budgets/BudgetPartialUsageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| historical no-request refusals do not make budget spend a lower bound | **duplicate**: It repeats the historical no-request exact-zero assertion already made by the historical no-card test in the same file, on the same history-read branch. | BudgetPartialUsageTest.kt > historical no-card no-request refusals keep budget spend exact |
| a no-card no-request refusal keeps current budget spend exact | **duplicate**: Same no-card zero pricing; the carded live-path refusal test covers spent(). | BudgetPartialUsageTest > historical no-card no-request refusals keep budget spend exact |
| a posted request with no report still makes budget spend incomplete | **duplicate**: Its only check, that usedUsd is null after an unreported posted request, is repeated twice in the same test and is also asserted by the torn-stream test, which fails for the same missing-output mistake. | BudgetPartialUsageTest.kt > a torn stream still charges reported input while its complete spend stays unknown |

### features/usage/src/test/kotlin/splice/usage/perf/PerfSummaryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unparseable outcome is unattributed, shown but never a failure | **duplicate**: Asserts that an unparseable outcome is not a failure and is listed, which the stops-and-cancellation test already checks with the same '?' tag and failure key set. | PerfSummaryTest > stops remain counted without failures while watchdog cancellation stays a failure |

### features/usage/src/test/kotlin/splice/usage/perf/PerfTurnsFilterTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Failed includes watchdog cancellation but excludes stops however many newer rows fill the list | **duplicate**: The turns 'failed' filter only calls OutcomeTags.isFailed, which the summary test pins for cancellation and stops; the list-order checks add nothing new. | PerfSummaryTest > stops remain counted without failures while watchdog cancellation stays a failure |
| local=0 leaves out the steps splice answered itself, and the count agrees | **duplicate**: local=0 exclusion is already asserted there by a count of 2502 that would read 2503 if the local step leaked in; the stamp list adds nothing. | PerfTurnUsageTest > whole-window usage precedes the row limit and excludes local steps and interval edges |

### features/usage/src/test/kotlin/splice/usage/perf/query/PerfComparisonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| post window only requests cannot appear in or truncate requested timeline | **duplicate**: Post-window requests are already shown absent from the timeline and counts by PerfComparisonTest's follow-through test, which has 25 such later requests beside the one selected request. | PerfComparisonTest > follow through retains late terminal usage without later requests displacing window representatives |

### features/usage/src/test/kotlin/splice/usage/perf/query/PerfLegacySummaryWireTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| nonempty legacy turns retain their counts and finite failure shares on the wire | **duplicate**: Counts, failure share and times there; the local-only test covers local_steps and row_count. | PerfLegacySummaryWireTest > a command with thousands of requests in the period keeps its failure share and its times |

### features/usage/src/test/kotlin/splice/usage/perf/query/PerfObjectiveCohortQueryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| named objective applies its stored cohort before folding and rejects conflicting selectors | **duplicate**: Its cohort-application and conflicting-selector checks are repeated, including the error status and absent counts, by the cache identity test that changes revision and cohort. | PerfObjectiveCacheIdentityTest > same named query inside cache lifetime follows current revision cohort and conflicts |

### features/usage/src/test/kotlin/splice/usage/quota/ClaudeUsageProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a body that names no window at all is nothing to record | **duplicate**: Its error-only 200 body fails unless a windowless body parses to null. | ClaudeUsageProbeTest > probe refusals cannot be decoded as full windows even when the body contains them |
| a refusal names its status rather than freezing the bars with no line | **duplicate**: A 429 refusal naming its status is a strict subset of the Claude probe test that checks 403, 429 and 500 each raise QuotaEndpointRefused with that status. | ClaudeUsageProbeTest > probe refusals cannot be decoded as full windows even when the body contains them |

### features/usage/src/test/kotlin/splice/usage/quota/CodexQuotaProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a usage endpoint that answers 401 fails the probe with its status | **duplicate**: Drives CodexQuotaProbe with 401 and asserts HTTP 401. | QuotaPollerTest > a usage endpoint refusing every poll logs once with its status and keeps the bars |

### features/usage/src/test/kotlin/splice/usage/quota/QuotaCadenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a cadence changed while the daemon runs is the length of the next wait | **duplicate**: Measured redundant; it only checks a raised interval reaches the next wait, which the retry-ladder test already asserts through the same live cadence read. | QuotaCadenceTest > a failure's doubled retry is capped by the cadence as it stands at that wait |

### features/usage/src/test/kotlin/splice/usage/quota/QuotaPollerDiagnosticsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| stopping the poller cancels a probe in flight instead of logging it as a failure | **duplicate**: Measured redundant; cancellation not being logged as a failure is asserted by the propagation test, and its stop-path extras add only a call count. | QuotaPollerDiagnosticsTest > a timeout that cancels the polling coroutine propagates instead of becoming a probe failure |

### features/usage/src/test/kotlin/splice/usage/quota/QuotaPollerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an HTTP refusal waits the full interval | **duplicate**: Measured redundant; the cooldown test already asserts a refused 429 is not retried before the interval through the scheduled pollOnce path. | QuotaPollerTest > an on-open HTTP refusal preserves the observation until its cooldown ends |

### features/usage/src/test/kotlin/splice/usage/quota/QuotaProbeNowRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a page-open request probes and the next request reuses its observation | **duplicate**: Measured redundant; the real console route test already asserts one provider probe and floor reuse with the retained date. | QuotaOpenControlTest.kt > guarded console probe fires once and a floor reuse retains its date |

### features/usage/src/test/kotlin/splice/usage/quota/QuotaProbesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| kimi api-key credentials send x-api-key and parse usage | **duplicate**: Exact header map with no Authorization; Kimi parser tests cover both percentages. | KimiQuotaProbeTest > kimi api-key GET sends x-api-key and Accept and no xAI headers |
| bearer credentials still send Authorization | **duplicate**: Asserts the Bearer Authorization header through the same BearerGetProbe. | CodexQuotaProbeTest > codex GET sends Authorization then Accept then ChatGPT-Account-Id and no xAI headers |

### features/usage/src/test/kotlin/splice/usage/quota/UsageFreshWindowsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a rate-limit reading 43 hours old does not report zero percent or a current limit | **duplicate**: Same staleness rule yields source none while retaining the reading. | UsageFreshWindowsTest > a rate-limit observation past fifteen minutes is no longer current |
| a reading 16 minutes old is not shown and does not warn | **duplicate**: Measured redundant; a 16-minute-old seven-day window being hidden is asserted by the stale-beside-current test, and its no-warn check repeats the warn test. | UsageFreshWindowsTest > a stale window beside a current one leaves only the current one |
| a reading 14 minutes old is shown and warns | **duplicate**: Measured redundant; a fresh window warning critical is asserted with the same warn path and a 60-second-old read, so the 14-minute boundary adds nothing. | UsageWarnPayloadTest > a subscription head's warn speaks for its fullest live plan window |
| a window that has reset is not shown even when just read | **duplicate**: Same QuotaFreshness reset rule; /api/usage only calls currentAt, covered by the 16-minute test. | StatuslineBarsTest > a window past its reset draws nothing, from the tracker or from the client |

### features/usage/src/test/kotlin/splice/usage/quota/UsageWarnPayloadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the payload's clock decides which windows have already reset | **duplicate**: Reset windows are silenced by policy; the fullest-live-window payload test covers the clock wiring. | UsageWarnPlanTest > a window whose reset has passed is history, not a limit |
| a head with no plan windows and no headers still reports none | **duplicate**: Only asserts the source is none when no plan windows or headers exist, a path the stale rate-limit test already reaches with source none. | UsageFreshWindowsTest > a rate-limit observation past fifteen minutes is no longer current |

### features/usage/src/test/kotlin/splice/usage/sources/EconomicsBackfillTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the rebuild reaches as far back as the window the install keeps | **duplicate**: Measured redundant; the 35-day versus forever reach is asserted by the widening test, which also checks the rebuilt hour appears. | EconomicsBackfillTest > widening the window rebuilds the hours it now reaches, with no restart |

### features/usage/src/test/kotlin/splice/usage/sources/PerfHistoryScaleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a broader window recovers cold skipped ranges in physical order | **duplicate**: Measured redundant; its window(5) and window(0) physical-order checks are repeated by the cold skip hint test on the same PerfRowsFileSource API. | PerfHistoryScaleTest > parsed timestamps defeat duplicate and escaped cold skip hints |

### features/usage/src/test/kotlin/splice/usage/sources/PerfRowFactsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a legacy row without the facts reads them as absent, never as empty | **duplicate**: Its legacy row asserts model, session, account, cacheCold and compact are null, all already asserted on the bare row of the named test. | PerfRowFactsTest > each fact is read by name, and an absent flag stays absent |
| a torn fact reads absent rather than carrying a replacement character | **duplicate**: A torn model with U+FFFD goes through the same string decoding as the outcome case, which already asserts the replacement char yields no fact. | PerfRowsFileSourceTest > a torn multi-byte char costs one row, a replacement char in the outcome makes it unattributed |

### features/usage/src/test/kotlin/splice/usage/sources/PerfRowTurnIdTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a row's turn is read by name, and a row without one reads it as absent | **duplicate**: Its turn-by-name read is asserted by PerfRowTurnIdTest digit-turn case, and its absent-turn check is asserted by the legacy-row test (assertNull(row.turn)). | PerfRowContractTest > partial legacy rows read alike with and without nested extensions |
| an id or a tag of digits alone stays out of the numeric bag | **duplicate**: Digit-only session and turn values are already asserted to stay out of the exact numeric field map in the legacy-row test. | PerfRowContractTest > partial legacy rows read alike with and without nested extensions |
| the response id and full session reach the row as facts, not counters | **duplicate**: Its session and response-id facts are asserted by the contract test, which also checks distinct session identities and that no session_id counter exists. | PerfRowContractTest > recorded failures retain distinct identities and only whole counters across reads |

### features/usage/src/test/kotlin/splice/usage/sources/PerfRowsFileSourceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a historical malformed line is counted and gives no row in a one hour window | **duplicate**: Its one-hour window with one malformed line asserts skipped equals 1 on the same file, which the cached variant already asserts. | PerfRowsFileSourceTest > a warm cached historical malformed line stays outside the requested window |
| an older valid row resets malformed attribution even after an in window row | **duplicate**: Its repeated malformed-count assertion adds nothing beyond the skipped-count checks in the multi-generation window test, which covers a torn line after in-window rows. | PerfRowsFileSourceTest > both generations are read, rows before since are skipped, malformed lines are ignored |
| the last row before the cutoff is kept as the drops baseline, whether skipped by hint or parsed | **duplicate**: Its drops-baseline values 8 and null for hinted and parsed pre-cutoff rows are the same baseline checks the torn-line test repeats on both paths. | PerfRowsFileSourceTest > a torn or counter-less line before the cutoff never erases the baseline sample |

### features/usage/src/test/kotlin/splice/usage/sources/PerfSessionAccountIndexTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| targeted listings decode history once per batch and no bytes for an identical listing | **duplicate**: Its repeated identical listing asserting no new decode is the same unchanged-listing decode check the restart-seed test already makes. | PerfSessionAccountIndexTest > restart seed selects newest known full session identity despite delayed append order |

### features/usage/src/test/kotlin/splice/usage/sources/PerfTurnsProjectionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a projected week completes to the same whole rows the whole-row window holds | **duplicate**: Its projected-week equals whole-window assertion repeats the small-data full-window equality check, and at 8 seconds it is the slowest test in the file. | PerfTurnsProjectionTest > all selectors price presence and encounter order match the original full window |

### features/usage/src/test/kotlin/splice/usage/sources/ProbeEconomicsHoursTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a mismatch before the newest probe refuses only its own hour | **duplicate**: Its mismatch-before-newest-probe setup yields the same not-read hour 20 that the later test asserts with the same one-of-two-requests log. | ProbeEconomicsHoursTest > an hour the log lacked is shown once a file brings its rows back |

### features/usage/src/test/kotlin/splice/usage/sources/ProbeEconomicsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a probe-only bucket disappears | **duplicate**: Its only assertion, empty rows for a probe-only input, is repeated at the end of the torn-probe repair test, which uses the same probe-only evidence. | ProbeEconomicsTest > a torn probe cannot freeze an empty correction and its repaired evidence is retried |
| rotated-away probe evidence cannot leave contaminated usage looking clean | **duplicate**: It builds the same rotated-away probe setup and asserts the same UNRECONCILED gap that the one-head-unavailable test already checks, adding nothing. | ProbeEconomicsTest > one head whose evidence does not reconcile answers unavailable while the others still answer |

### features/usage/src/test/kotlin/splice/usage/sources/observability/PerfAggregateStoreTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a clean offline reader preserves writer identity without inventing its own transition | **duplicate**: Asserts offline readers leave the checkpoint untouched and report no false uncertainty. | PerfHistorySafetyTest > pending work after a clean close remains uncertain to an offline reader |

### features/usage/src/test/kotlin/splice/usage/sources/observability/PerfCursorCapacityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| oversized expired inventories recover through bounded cleanup without evicting a live continuation | **duplicate**: Its expired-cleanup recovery and live-continuation checks match the expired-tail test, which also asserts complete recovery with 100 rows and the retained continuation. | PerfCursorCapacityTest > expired tail beyond a live prefix is reached across source instances before fresh admission |

### features/usage/src/test/kotlin/splice/usage/sources/observability/PerfEvidenceCoverageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an enabled idle producer proves zero events without inventing event extents | **duplicate**: Its idle 4000-5000 window is asserted complete with 1000 ms observed. | PerfEvidenceCoverageTest > a head that is gone holds back neither the settled horizon nor fleet-wide coverage |

### features/usage/src/test/kotlin/splice/usage/sources/observability/PerfEvidenceScratchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a failed cursor expiry cleanup does not replace a successful evidence scan | **duplicate**: It runs the same failedCleanup setup and asserts the same complete 200 ms read that the cancelled-fallback test already asserts. | PerfEvidenceScratchTest > cancelled fallback releases its lease and a subsequent real read remains complete |

### features/usage/src/test/kotlin/splice/usage/sources/observability/PerfHistoryWindowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a full week of retained hourly history returns every count and histogram | **duplicate**: It calls the same window helper as the full-day test with only the interval count changed, and the flag marks it measured-redundant. | PerfHistoryWindowTest > a full day larger than one MiB returns every count and histogram at an explicit coarser resolution |

### features/usage/src/test/kotlin/splice/usage/statusline/SessionCostTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a row whose cached count exceeds its input floors the miss bucket instead of crediting it | **duplicate**: Its cached-only floor check is the same max-zero clamp that the two-bucket test exercises with the same assertion shape, and it is flagged measured-redundant. | SessionCostTest > a row whose two cache buckets together exceed its input floors the miss bucket |
| the segment renders the REAL rows at the real rate, cent for cent | **duplicate**: Despite its name it only asserts the segment has no dollar sign for the same rows that the covering test already proves have no price, so it checks no amount. | SessionCostTest > legacy rows retain known cache arithmetic but cannot invent missing cache-write measurements |

### features/usage/src/test/kotlin/splice/usage/statusline/SessionCostUnknownUsageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a no-request refusal cannot turn an exact session price into a lower bound | **duplicate**: Same no-request refusal stays exact zero, not a lower bound. | SessionCostUnknownUsageTest > a refusal-only session has exact zero without a seeded posted row |
| a posted wholly unreported turn makes a known session a lower bound | **duplicate**: Same transport-start row, lower bound and 0.00027 figure. | SessionCostUnknownUsageTest > a websocket abort before any event stays unknown even with zero attempts |

### features/usage/src/test/kotlin/splice/usage/statusline/SessionUnreportedStatuslineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a posted unreported turn renders known session spend as a lower bound | **duplicate**: It asserts the same contains-the-lower-bound-mark result as the covering test on the same rendering path, and is flagged measured-redundant. | SessionUnreportedStatuslineTest > the persisted usage coverage count itself labels a lower bound |

### features/usage/src/test/kotlin/splice/usage/statusline/StatuslineHeldTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a minute or more reads in minutes | **duplicate**: Same AgeText minutes; StatuslineHeldTest's seconds test covers the wiring. | DoctorReportHardeningTest > the last failure's age reads in the largest whole unit |
| a wait of hours reads in hours, as splice status and doctor say it | **duplicate**: Asserts AgeText.ago hours; the held line only calls it. | AccountStatusTest > future countdowns round up without changing elapsed ages |

### features/usage/src/test/kotlin/splice/usage/statusline/StatuslineJsonNullTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a null display_name falls through to the model id instead of rendering the word null | **duplicate**: It exercises the same JsonNull-to-content fallback as the covering null-field test and is flagged measured-redundant, so one sibling already fails in its place. | StatuslineJsonNullTest > a null workspace current_dir falls through to cwd instead of rendering the word null |

### features/usage/src/test/kotlin/splice/usage/statusline/StatuslineRouteBodyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a declared length over the cap is refused before the body is read | **duplicate**: It only checks the 413 status for an oversized body, which the streamed arm also asserts through the same route, and is flagged measured-redundant. | StatuslineRouteBodyTest > a streamed body with no declared length is refused once it passes the cap |

### features/usage/src/test/kotlin/splice/usage/statusline/StatuslineScaledRowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a 1m row's post teaches nothing about the env | **duplicate**: Its only claim, that a 1m row teaches no window, is repeated by the open-head test's hinted-1m assertion on the same ClientWindows path, and it is flagged measured-redundant. | StatuslineScaledRowTest > an open Claude head learns the divisor while presented and 1m rows do not |
