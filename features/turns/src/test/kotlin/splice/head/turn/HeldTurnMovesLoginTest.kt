// NEW: Dec 25, 2026. Two turns held on one login: the first sends the login's probe, is refused, and moves to another
// login. It stayed the login's probe in flight for as long as it streamed there, so the second turn, still held on the
// first login, never got a probe of its own.
package splice.head.turn

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.FailureCause
import splice.core.failure.Lift
import splice.core.failure.LimitWindow
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.perf.TurnPerf
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.WatchdogBudget
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadDeps
import splice.head.HeadHealthCounters
import splice.head.TestResponsesProvider
import splice.head.admission.admittedSlot
import splice.head.headDeps
import splice.head.testVoice
import splice.head.wire.ClientChannel
import splice.head.wire.CollectingTerminal
import splice.head.wire.ImmediateSseWriter
import splice.head.wire.UsagePayloadBuilder
import splice.upstream.BuiltTurn
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Waiter
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.AccountQuotaSource
import splice.upstream.credentials.AccountSelection
import splice.upstream.credentials.PoolAccount
import splice.upstream.credentials.Selection
import splice.upstream.retry.HoldAsk
import splice.upstream.retry.HoldEnd
import splice.upstream.retry.InflightGate
import splice.upstream.retry.Probes
import splice.upstream.retry.RateLimitCooldown
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours

/** Where the wall clock starts: Dec 25, 2026, 12:00 UTC. */
private val HELD_AT: Long = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()

private const val LOGIN_A = "login-a"
private const val LOGIN_B = "login-b"
private const val MODEL = "synthetic"

/** The login's first probe with no stated reset, and its second, two minutes after that one was sent. */
private const val FIRST_PROBE_MS = 60_000L
private const val SECOND_PROBE_MS = 180_000L

private class HeldLogin : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("synthetic-token", "synthetic-account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@OptIn(ExperimentalCoroutinesApi::class)
class HeldTurnMovesLoginTest {
    @Test
    fun `a turn held on a login gets its own probe while the turn that left it streams on another`(
        @TempDir tmp: Path,
    ) = runTest {
        val wall = WallClock { HELD_AT + currentTime }
        val factory = factory(tmp, ElapsedClock { currentTime }, RetryPacing(Waiter { ms -> delay(ms) }, wall))
        val first = drive(factory)
        val second = drive(factory)
        try {
            val probing = async { hold(first, order = 0) }
            runCurrent()
            val waiting = async { hold(second, order = 1) }
            assertEquals(HoldEnd.RESUME, probing.await())
            assertEquals(FIRST_PROBE_MS, currentTime, "the turn held longest sends the login's probe")
            assertFalse(waiting.isCompleted, "one probe goes at a time")

            // The probe was refused: the first turn goes on with the other login, and nothing answers it on this one.
            first.adopt(onLoginB(wall), first.quota)

            assertEquals(HoldEnd.RESUME, waiting.await(), "the second turn sends the next probe itself")
            assertEquals(SECOND_PROBE_MS, currentTime)
        } finally {
            first.slot.release()
            second.slot.release()
        }
    }

    private suspend fun hold(drive: TurnDrive, order: Int): HoldEnd = requireNotNull(drive.retry).waits.hold(
        HoldAsk(
            FailureCause.Provider.Limited(Lift.Unstated, LimitWindow.FIVE_HOUR),
            Position(Moment.BEFORE_COMMIT, false),
            until = null,
            probes = Probes.UNSTATED,
            login = LOGIN_A,
            heldSinceMs = HELD_AT + order,
        ),
    )

    /** What a pool answers a turn that login-a refused. */
    private fun onLoginB(wall: WallClock): AccountSelection {
        val pool = AccountPool(
            listOf(LOGIN_A, LOGIN_B).map { label ->
                PoolAccount(
                    label = label,
                    primary = label == LOGIN_A,
                    auth = HeldLogin(),
                    quota = AccountQuotaSource { null },
                    cooldown = RateLimitCooldown(ElapsedClock { 0L }),
                )
            },
            wall,
        )
        return (pool.select(null, excluded = setOf(LOGIN_A)) as Selection.Chosen).account
    }

    private fun factory(tmp: Path, clock: ElapsedClock, pacing: RetryPacing): TurnDriveFactory {
        val provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = MODEL, label = MODEL),
                catalog = ModelCatalog(
                    discoveryPrefix = "synthetic-",
                    models = listOf(ModelEntry(MODEL, contextWindow = 200_000)),
                    defaultContextWindow = 200_000,
                ),
                pinnedModel = MODEL,
                auth = HeldLogin(),
                locations = ProviderLocations(baseUrl = "http://synthetic.invalid"),
                watchdog = WatchdogBudget(1.hours, 1.hours, 1.hours),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.OFF, false, "high", null),
        )
        val upstream = UpstreamClient(totalTimeoutMs = 1.hours.inWholeMilliseconds, pacing = pacing, clock = clock)
        val deps = headDeps(tmp, upstream, seams = HeadDeps.HeadSeams(clock = clock))
        return TurnDriveFactory(provider, deps, HeadHealthCounters())
    }

    private suspend fun drive(factory: TurnDriveFactory): TurnDrive {
        val meta = TurnMeta(
            compact = false,
            reasoning = TurnReasoning(ReasoningDisplay.OFF, effort = "high", summary = null, budgetTokens = null),
            route = TurnRoute(stream = true, originalModel = MODEL, upstreamModel = MODEL, clientMaxTokens = 100),
        )
        return factory.assembleDrive(
            TurnInputs(
                built = BuiltTurn(buildJsonObject { }, meta),
                slot = TurnSlot(InflightGate({ 0 }).admittedSlot()) {},
                t0 = 0L,
                perf = TurnPerf(),
                trace = null,
                voice = testVoice,
            ),
            CollectingTerminal(MODEL, UsagePayloadBuilder { buildJsonObject { } }, voice = testVoice),
            ClientChannel(ImmediateSseWriter(writeRaw = {}, flushRaw = {}), Mutex(), AtomicBoolean(false)),
        )
    }
}
