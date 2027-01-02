// NEW: failure-handling slice 0, the harness. A real provider of each API type in front of the scripted provider, on
// the virtual clock, assembled from HeadDepsFixture's headDeps and headStores.
//
// gateway-only, slice a: each is served the way the gateway serves a provider, by a ProviderRuntime behind a loopback
// door the fixture owns (ScriptedDoor), so what a test proves through a scripted head is what a gateway turn meets.
// ScriptedHeads.listeners still builds a head on a port of its own (HeadServer), for the tests of what only a per-head
// listener does; they are deleted with the listener.
//
// heads removal, gap 6: a provider the gateway serves is never restarted in place, so ScriptedHead.restart is the
// daemon's restart for it: the runtime is stopped as the daemon stops one, and the next daemon's runtime opens over the
// same files with nothing kept in memory (HeadLife).
package splice.head.scripted

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import splice.core.auth.AuthDescription
import splice.core.auth.ClientAuthProvider
import splice.core.auth.Credentials
import splice.core.auth.LoginAnswer
import splice.core.auth.RefreshableAuthProvider
import splice.core.budget.HeadBudget
import splice.core.budget.NoHeadBudget
import splice.core.config.SettingPlace
import splice.core.failure.FailureCause
import splice.core.failure.Lift
import splice.core.failure.VoiceFacts
import splice.core.head.HeldTurnReading
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.perf.observation.NoPerfObserver
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfObserver
import splice.core.perf.observation.PerfRecorder
import splice.core.turn.WatchdogBudget
import splice.core.usage.QuotaSnapshot
import splice.core.util.LogSink
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.dialect.anthropic.failure.AnthropicReplies
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.failure.ChatReplies
import splice.dialect.responses.ResponsesReplies
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.ProviderRuntime
import splice.head.headDeps
import splice.head.headStores
import splice.head.quotaFor
import splice.head.turn.LiveTurns
import splice.head.usage.QuotaTracker
import splice.storage.io.AsyncFileIo
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Waiter
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.AccountQuotaSource
import splice.upstream.credentials.PoolAccount
import splice.upstream.failure.Replies
import splice.upstream.retry.InflightGate
import splice.upstream.retry.RateLimitCooldown
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import java.net.URI
import java.nio.file.Path
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** How long a head waits on anything when a test does not say: longer than any test's virtual wait. */
private const val BUDGET_HOURS = 12

/** The model every head serves, and its window. */
private const val MODEL = "scripted-model"
private const val CONTEXT_WINDOW = 200_000L

/** The zone every scripted head says a time in, so a line reads the same on any machine (failure-handling slice 2). */
private val LINE_ZONE: ZoneId = ZoneId.of("America/Chicago")

/** The kind of the one scripted head whose model server runs on this machine. */
private const val LOCAL_KIND = "local"

/** The account the scripted login names. Not a real one: the provider reads none. */
private const val PROVIDER_ACCOUNT = "scripted-account"

/** The tokens a head's own scripted login signs its requests with: [FIRST] until a renewal, then the one each renewal
 *  mints, a new token per exchange as a provider's token endpoint mints one. A test reads on the wire which of them a
 *  request carried, so a renewal is seen where the provider sees it. Not real credentials: the provider reads none. */
public object ScriptedLogin {
    public const val FIRST: String = "scripted-provider-token"

    /** The token the [exchange]th renewal of a head's login mints, counting from 1. */
    public fun renewed(exchange: Int): String = "$FIRST-renewed-$exchange"

    /** The token the pooled login named [login] signs with, so a test reads on the wire which login a request rode. */
    public fun of(login: String): String = "$FIRST-$login"
}

/**
 * The knobs a test may set on a head. [maxInflight] and [maxQueued] are the gate's limits, 0 for no limit, so a
 * head that refuses a third request is `HeadShape(maxInflight = 1, maxQueued = 1)`. How often a failure is sent again
 * is RetryEngine's alone. [budget] is every watchdog tier and the upstream deadline: far longer than any test's
 * virtual wait, so no watchdog fires unless a test shortens it. [firstOutput] shortens only the tier a round is held
 * to before the client saw content, and [progressCap] only the whole turn's no-progress limit, so a test can make
 * one of them fire and not the other. [relayed] puts a [PathRelay] between the head and the provider. [model] is the
 * one model the head serves, for a provider that reads which model answered (codex's reasoning cut).
 * [leavesOutUnknown] is the knob `leaveOutUnknownFields`.
 */
public data class HeadShape(
    val maxInflight: Int = 0,
    val maxQueued: Int = 0,
    val budget: Duration = BUDGET_HOURS.hours,
    val firstOutput: Duration = budget,
    val progressCap: Duration = budget,
    val relayed: Boolean = false,
    val model: String = MODEL,
    val leavesOutUnknown: Boolean = true,
)

/** What a scripted head's lines name besides the failure (failure-handling slice 2): the command that signs it in and
 *  the provider a person pays or signs in with. A head names neither unless its test says which. Only the local head's
 *  model server runs on this machine, as only a local family's does in the daemon. */
public data class HeadSays(val loginCommand: String = "", val providerName: String? = null)

/**
 * The head's own waits (the drain's and the stop seal's polls): on the virtual clock while the head serves, and a
 * bare yield while it stops, because the stop measures its deadlines in real time and a parked poll on a clock no
 * one moves would hold the stop forever.
 */
internal class HeadWaiter(private val time: VirtualTime) : Waiter {
    @Volatile var stopping: Boolean = false

    override suspend fun wait(ms: Long) {
        if (stopping) yield() else time.waiter.wait(ms)
    }

    /** How long the head's virtual clock has run, the clock [ProviderRequest.at] is read on. */
    fun passed(): Duration = time.passed()
}

/**
 * What one daemon's life holds of a scripted head: what serves its provider, and everything that serving keeps in
 * memory. A listener's head keeps its one life through a restart. A provider the gateway serves gets a new one at
 * [ScriptedHead.restart], as the next daemon builds its own over the files the last one left.
 */
internal data class HeadLife(
    val serving: HeadServing,
    val waiter: HeadWaiter,
    val liveTurns: LiveTurns,
    val gate: InflightGate,
    val wiring: HeadWiring,
)

/** One served provider, the client in front of it, and the seams a test drives it through. */
public class ScriptedHead internal constructor(
    /** Builds the next daemon's life over the same files. */
    private val lives: () -> HeadLife,
    private val model: String,
    private val lines: List<String>,
) {
    @Volatile
    private var life: HeadLife = lives()
    private val serving: HeadServing get() = life.serving
    private val wiring: HeadWiring get() = life.wiring

    /** The head's running turns: what the console lists and stops. */
    public val liveTurns: LiveTurns get() = life.liveTurns

    /** The head's admission gate. */
    public val gate: InflightGate get() = life.gate

    /** One reader per port the head listened on, so a stream opened before a restart keeps its connection. */
    private val readers = ConcurrentHashMap<Int, ClientReader>()

    /** The port its turns are reached on: the fixture's door in front of its runtime, or a listener's own, which a
     *  restart moves. */
    public val port: Int get() = serving.port

    /** Claude Code's side of this head, on the port it is reached on now. */
    public val client: ClientReader get() = readers.computeIfAbsent(serving.port) {
        ClientReader(it, model, clock = { life.waiter.passed() })
    }

    /** The turns the head holds until their cause lifts, as status reads them (failure-handling slice 5). */
    public fun heldTurns(): List<HeldTurnReading> = serving.heldTurns()

    /** Lines the head logged, in order. */
    public val log: List<String> get() = lines.toList()

    /** The JSONL file the head writes each turn's perf row to. */
    public val perfFile: Path get() = wiring.perfFile

    /** The relay between the head and the provider; a test makes it refuse new connections. Fails on a head built
     *  without [HeadShape.relayed]. */
    public val relay: PathRelay get() = checkNotNull(wiring.relay) { "this head was built without a relay" }

    /** Records [reading] as the head's quota poller would, on a head built to track its quota. */
    public fun quotaReading(reading: QuotaSnapshot) {
        checkNotNull(wiring.quota) { "this head was built without a quota tracker" }.record(reading)
    }

    /** Adds the login [name] to this pooled head, last in its order, as an operator adding an account does. */
    public fun addLogin(name: String) {
        val pool = checkNotNull(wiring.pool) { "this head was built without a pool" }
        pool.members = pool.members + wiring.login(name)
        pool.order = pool.order + name
    }

    /** Signs the pooled login [label] in to another account, [account]: its label and its place in the order stay, and
     *  its sends carry [ScriptedLogin.of] [account], as Claude Code's own login does after a person's /login. */
    public fun signInAs(label: String, account: String) {
        val pool = checkNotNull(wiring.pool) { "this head was built without a pool" }
        pool.members = pool.members.map { held ->
            if (held.label == label) wiring.login(account).copy(label = label, primary = held.primary) else held
        }
    }

    /** Says the pooled login [label] can be asked again, as a person pressing Try again on its card does. */
    public fun askAgain(label: String) {
        checkNotNull(wiring.pool) { "this head was built without a pool" }.askAgain(label)
    }

    /** Returns once [count] requests wait in the gate's queue. The gate signals nothing when one joins, so this
     *  looks again each time the test's coroutine runs. */
    public suspend fun awaitQueued(count: Int) {
        while (gate.snapshot().queued < count) yield()
    }

    /**
     * Restarts what serves this provider. A listener's head ([ScriptedHeads.listeners]) restarts in place, as splice
     * restarts a head: drain, end what still runs, listen again. A provider the gateway serves is never restarted
     * alone, so for it this is the daemon's restart: its runtime stops as the daemon stops one (what still runs is cut
     * with the restart line and the books are written), and the next daemon's runtime opens over the same files on a
     * door of its own, with no hold, cooldown or running turn carried over in memory.
     */
    public suspend fun restart() {
        val ending = life
        ending.waiter.stopping = true
        if (ending.serving.restartsInPlace) {
            try {
                ending.serving.restart()
            } finally {
                ending.waiter.stopping = false
            }
            return
        }
        try {
            ending.serving.stop()
        } finally {
            ending.wiring.relay?.close()
        }
        // The next daemon reads what the last one wrote, so every queued write lands first, as at a process's exit.
        check(AsyncFileIo.drain()) { "the stopped daemon's queued writes did not land" }
        life = lives().also { it.serving.start() }
    }

    /** Stops the head and the readers in front of it. */
    public suspend fun stop() {
        life.waiter.stopping = true
        try {
            serving.stop()
        } finally {
            readers.values.forEach(ClientReader::close)
            readers.clear()
            wiring.relay?.close()
        }
    }

    internal suspend fun start(): Unit = serving.start()
}

/** Where a head's records go, the relay it reaches the provider through, when it has one, the quota tracker a test
 *  records a reading into and the pool a test adds a login to. */
internal data class HeadWiring(
    val perfFile: Path,
    val relay: PathRelay?,
    val quota: QuotaTracker? = null,
    val pool: AccountPool? = null,
    val login: (String) -> PoolAccount = { error("this head holds no pool") },
)

/** The scripted provider's credential: always there, never refused. Each renewal mints the next token
 *  ([ScriptedLogin.renewed]), as a provider's token exchange does, and the requests after it carry that one. */
private class ScriptedAuth : RefreshableAuthProvider {
    private val exchanges = AtomicInteger()

    @Volatile private var token: String = ScriptedLogin.FIRST

    override suspend fun credentials(): Credentials = Credentials.Bearer(token, PROVIDER_ACCOUNT)

    override suspend fun refresh(): Credentials {
        token = ScriptedLogin.renewed(exchanges.incrementAndGet())
        return credentials()
    }

    override suspend fun describe(): AuthDescription = AuthDescription(present = true, kind = "scripted")
}

/** A login its provider own mint refuses, with the reason it gave: Muse answer a key mint that granted nothing this
 *  way (LoginAnswer.Refused), so the turn ends with that reason instead of telling a signed-in person to sign in. */
private class RefusingAuth(private val cause: FailureCause.Provider) : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials? = null

    override suspend fun refresh(): Credentials? = null

    override suspend fun answer(): LoginAnswer = LoginAnswer.Refused(cause)

    override suspend fun describe(): AuthDescription = AuthDescription(present = true, kind = "scripted-refused")
}

/** One login of a head's pool: it signs with its own token, [ScriptedLogin.of] its [name], and is never refused. */
private class PooledLogin(private val name: String) : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer(ScriptedLogin.of(name), PROVIDER_ACCOUNT)

    override suspend fun refresh(): Credentials = credentials()

    override suspend fun describe(): AuthDescription = AuthDescription(present = true, kind = "scripted")
}

/** A login that is gone: no credential to send and none to refresh, so a turn ends before any provider request. */
private class SignedOutAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials? = null

    override suspend fun refresh(): Credentials? = null

    override suspend fun describe(): AuthDescription = AuthDescription(present = false, kind = "scripted")
}

/** The login a head signs its provider requests with. */
internal enum class HeadLogin {
    /** The scripted provider's own credential. */
    SCRIPTED,

    /** None: the head's login is gone. */
    SIGNED_OUT,

    /** The caller's own, forwarded on each turn, as a head that serves a LAN share's nodes takes it. */
    FORWARDED,

    /** A login whose own mint refuses it: an inactive subscription, and a mint that denied it outright. */
    REFUSED_SUBSCRIPTION,
    REFUSED_LOGIN,
    ;

    fun auth(key: String): RefreshableAuthProvider = when (this) {
        SCRIPTED -> ScriptedAuth()
        SIGNED_OUT -> SignedOutAuth()
        FORWARDED -> ClientAuthProvider(key)
        REFUSED_SUBSCRIPTION -> RefusingAuth(FailureCause.Provider.NeedsPayment(Lift.Unstated, subscription = true))
        REFUSED_LOGIN -> RefusingAuth(FailureCause.Provider.Forbidden())
    }
}

/** What a head serves on: its one [login], or the named logins of a [pool] (none when empty), and the spending
 *  [budget] that admits each of its turns, none when null. */
internal data class HeadAccounts(
    val login: HeadLogin = HeadLogin.SCRIPTED,
    val pool: List<String> = emptyList(),
    val budget: HeadBudget? = null,
    val tracksQuota: Boolean = false,
) {
    /** The pool the head holds its named logins in, on [time]'s clocks, or null for a head with one login: the first is
     *  the primary, and a turn takes the first free one in this order (AccountPool.order). */
    fun loginPool(time: VirtualTime): AccountPool? = pool.takeIf { it.isNotEmpty() }?.let { logins ->
        AccountPool(
            logins.mapIndexed { index, name ->
                login(name, primary = index == 0, time)
            },
            time.wall,
        ).also { it.order = logins }
    }

    /** The pooled login [name], signing with its own token, on [time]'s clocks. */
    fun login(name: String, primary: Boolean, time: VirtualTime): PoolAccount = PoolAccount(
        label = name,
        primary = primary,
        auth = PooledLogin(name),
        quota = AccountQuotaSource { null },
        cooldown = RateLimitCooldown(time.elapsed, time.wall),
    )
}

/** What a head is built from, which every daemon's life of it is built from again. */
internal data class HeadPlan(
    val key: String,
    val kind: String,
    val suffix: String,
    val shape: HeadShape,
    val accounts: HeadAccounts,
    val says: HeadSays,
)

/** What every head of one test shares: where they store what they keep, their clock, the one provider they talk to
 *  and the heads built so far. */
internal class ScriptedRig(
    val tmp: Path,
    val time: VirtualTime,
    val sessions: HeadDeps.SessionSeams,
    val observer: PerfObserver,
) {
    val provider: ScriptedProvider = ScriptedProvider(time)
    val heads = CopyOnWriteArrayList<ScriptedHead>()
    val built = AtomicInteger()

    /** Releases the provider's holds, stops every head, closes the clock and stops the provider, even when the caller
     *  was cancelled. A stop that fails keeps none of the others from running: the first failure is thrown, and the
     *  later ones ride on it as suppressed exceptions. */
    suspend fun stop() {
        provider.release()
        val failures = withContext(NonCancellable) {
            val stops = heads.map { head -> runCatching { head.stop() } }
            heads.clear()
            time.close()
            stops + runCatching { provider.stop() }
        }.mapNotNull { it.exceptionOrNull() }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }
}

/**
 * Builds a provider of each API type in front of one [provider], on [time], storing what they keep under a test's
 * folder. Each is served as the gateway serves it: a ProviderRuntime behind the fixture's own loopback door. Those
 * [listeners] builds are heads on a port of their own instead.
 */
public class ScriptedHeads internal constructor(private val rig: ScriptedRig, private val listens: Boolean) {
    public constructor(
        tmp: Path,
        time: VirtualTime,
        sessions: HeadDeps.SessionSeams = HeadDeps.SessionSeams(),
        observer: PerfObserver = NoPerfObserver,
    ) : this(ScriptedRig(tmp, time, sessions, observer), listens = false)

    private val tmp: Path get() = rig.tmp
    private val heads get() = rig.heads
    internal val built: AtomicInteger get() = rig.built

    /** The clock every head built here runs on. */
    public val time: VirtualTime get() = rig.time

    /** The provider every head built here talks to. */
    public val provider: ScriptedProvider get() = rig.provider

    /** Providers the gateway serves with no head at all (gateway-no-heads), in front of the same [provider]. */
    public val headless: HeadlessProviders = HeadlessProviders(this, rig.tmp)

    /**
     * The same builders, each making a head on a port of its own (HeadServer) in front of the same [provider]. Only
     * for a test of what a per-head listener alone does (a head restarted by itself, a caller's own login forwarded
     * upstream, the LAN share's word at a head's port), and for one the gateway answers differently today (which of
     * Claude Code's requests it reads as a side request). Each such test is deleted with the listener, or built the
     * gateway's way once the gateway answers as it asks.
     */
    public val listeners: ScriptedHeads = if (listens) this else ScriptedHeads(rig, listens = true)

    /** An Anthropic Messages passthrough head. [replies] is how it reads its own failures: a vendor's own reading
     *  (Kimi's, Claude's) where a test names one, and the Anthropic standard otherwise. [tracksQuota] gives it the
     *  quota tracker its poller records into ([ScriptedHead.quotaReading]). */
    public suspend fun anthropic(
        shape: HeadShape = HeadShape(),
        replies: Replies = Replies(AnthropicReplies),
        says: HeadSays = HeadSays(),
        tracksQuota: Boolean = false,
    ): ScriptedHead =
        head("anthropic", shape, HeadAccounts(tracksQuota = tracksQuota), says) { tuning, _ ->
            PassthroughProvider(tuning, PassthroughQuirks(tuning.key), replies = replies)
        }

    /** An OpenAI Chat Completions head on a hosted vendor's profile. */
    public suspend fun chat(
        shape: HeadShape = HeadShape(),
        says: HeadSays = HeadSays(),
        replies: Replies = Replies(ChatReplies),
    ): ScriptedHead =
        head("chat", shape, says = says) { tuning, _ -> ScriptedChatProvider(tuning, ChatQuirks(tuning.key), replies) }

    /** An OpenAI Chat Completions head on a local runtime's profile: usage in the stream, reasoning replayed. */
    public suspend fun localChat(
        shape: HeadShape = HeadShape(),
        replies: Replies = Replies(ChatReplies),
    ): ScriptedHead =
        head(LOCAL_KIND, shape) { tuning, _ ->
            ScriptedChatProvider(
                tuning,
                ChatQuirks(tuning.key).withStreamUsageToml(true).withReplayReasoning(true),
                replies,
            )
        }

    /** An OpenAI Chat Completions head whose login is gone. */
    public suspend fun signedOutChat(shape: HeadShape = HeadShape(), says: HeadSays = HeadSays()): ScriptedHead =
        head("signed-out", shape, HeadAccounts(HeadLogin.SIGNED_OUT), says) { tuning, _ ->
            ScriptedChatProvider(tuning, ChatQuirks(tuning.key))
        }

    /** An OpenAI Chat Completions head whose spending [budget] admits each of its turns first. */
    public suspend fun budgetedChat(budget: HeadBudget): ScriptedHead =
        head("budgeted", HeadShape(), HeadAccounts(budget = budget)) { tuning, _ ->
            ScriptedChatProvider(tuning, ChatQuirks(tuning.key))
        }

    /** An Anthropic Messages passthrough head with no login of its own: each turn runs on the caller's
     *  (HeadPolicy.forwardClientAuth), as on a head a LAN share's nodes reach. */
    public suspend fun forwardingAnthropic(shape: HeadShape = HeadShape()): ScriptedHead =
        head("forwarding", shape, HeadAccounts(HeadLogin.FORWARDED)) { tuning, _ ->
            PassthroughProvider(tuning, PassthroughQuirks(tuning.key))
        }

    /** An Anthropic Messages passthrough head that holds one login per name in [logins], as a command with added
     *  accounts holds them (AccountPool): each signs with [ScriptedLogin.of] its name, the first is the primary, and a
     *  turn takes the first free one in this order. [replies] and [says] as [anthropic] and [chat] take them. */
    public suspend fun pooledAnthropic(
        logins: List<String>,
        replies: Replies = Replies(AnthropicReplies),
        says: HeadSays = HeadSays(),
    ): ScriptedHead =
        head("pooled", HeadShape(), HeadAccounts(pool = logins), says) { tuning, _ ->
            PassthroughProvider(tuning, PassthroughQuirks(tuning.key), replies = replies)
        }

    /** An OpenAI Responses head over HTTP. [replies] is how it reads its own failures: a vendor's own reading (Muse's,
     *  codex's) where a test names one, and the Responses standard otherwise. */
    public suspend fun responses(
        shape: HeadShape = HeadShape(),
        replies: Replies = Replies(ResponsesReplies),
    ): ScriptedHead =
        head("responses", shape) { tuning, log ->
            ScriptedResponsesProvider(tuning, webSocket = false, log, replies)
        }

    /** An OpenAI Responses head whose rounds ride the websocket. */
    public suspend fun responsesOverWebSocket(
        shape: HeadShape = HeadShape(),
        replies: Replies = Replies(ResponsesReplies),
    ): ScriptedHead =
        head("responses-ws", shape) { tuning, log ->
            ScriptedResponsesProvider(tuning, webSocket = true, log, replies)
        }

    /** A Responses head whose login its provider own mint refuses: [subscription] asks for the refusal of an inactive
     *  subscription, and false for a mint that denied the login outright. [says] names the command that signs this
     *  head in, so a test can tell a refusal that names it from one that does not. */
    public suspend fun refusedResponses(
        subscription: Boolean,
        shape: HeadShape = HeadShape(),
        says: HeadSays = HeadSays(),
    ): ScriptedHead {
        val login = if (subscription) HeadLogin.REFUSED_SUBSCRIPTION else HeadLogin.REFUSED_LOGIN
        return head("refused", shape, HeadAccounts(login), says) { tuning, log ->
            ScriptedResponsesProvider(tuning, false, log)
        }
    }

    /** A head of [kind] whose provider [build] makes, for a provider this file does not build, such as a codex head. */
    public suspend fun custom(
        kind: String,
        shape: HeadShape = HeadShape(),
        build: (ProviderTuning, LogSink) -> Provider,
    ): ScriptedHead = head(kind, shape, HeadAccounts(), build = build)

    /** Stops every head built here and by [listeners], then the clock and the provider, even when the caller was
     *  cancelled. The first failure to stop is thrown, and the later ones ride on it as suppressed exceptions. */
    public suspend fun stop(): Unit = rig.stop()

    private suspend fun head(
        kind: String,
        shape: HeadShape,
        accounts: HeadAccounts = HeadAccounts(),
        says: HeadSays = HeadSays(),
        build: (ProviderTuning, LogSink) -> Provider,
    ): ScriptedHead {
        check(listens || accounts.login != HeadLogin.FORWARDED) {
            "the gateway runs no turn on its caller's own login (GatewayUpstreamHeaders): build this head from " +
                "ScriptedHeads.listeners"
        }
        provider.start()
        val key = "scripted-$kind"
        val lines = CopyOnWriteArrayList<String>()
        val suffix = "-$key-${built.incrementAndGet()}"
        val plan = HeadPlan(key, kind, suffix, shape, accounts, says)
        val head = ScriptedHead({ life(plan, LogSink { lines += it }, build) }, "claude-$key--${shape.model}", lines)
        heads += head
        head.start()
        return head
    }

    /** One daemon's life of the head [plan] names: every store opened from the files under its suffix, and nothing
     *  in memory from a life before it. */
    private fun life(plan: HeadPlan, log: LogSink, build: (ProviderTuning, LogSink) -> Provider): HeadLife {
        val key = plan.key
        val kind = plan.kind
        val suffix = plan.suffix
        val shape = plan.shape
        val accounts = plan.accounts
        val says = plan.says
        val waiter = HeadWaiter(time)
        val gate = InflightGate({ shape.maxInflight }, { shape.maxQueued }, time.elapsed)
        val liveTurns = LiveTurns(time.elapsed)
        val upstream = UpstreamClient(
            totalTimeoutMs = shape.budget.inWholeMilliseconds,
            // The virtual wall clock dates each failed answer, so a recorded reset reads as its provider meant it.
            pacing = RetryPacing(waiter = time.waiter, wall = time.wall),
            clock = time.elapsed,
        )
        val seams = HeadDeps.HeadSeams(
            time.elapsed,
            waiter,
            HeadDeps.HeadTicks(time.ticker, time.ticker),
            session = rig.sessions,
        )
        val base = headDeps(tmp, upstream, log, gate, seams)
        val pool = accounts.loginPool(time)
        val quota = if (accounts.tracksQuota) QuotaTracker(tmp.resolve("quota$suffix.json"), time.wall) else null
        val stores = headStores(tmp, suffix = suffix)
        val identity = PerfIdentity(key, kind, shape.model, suffix)
        val observations = PerfRecorder(identity, rig.observer, time.elapsed, time.wall)
        val deps = base.copy(
            traffic = base.traffic.copy(liveTurns = liveTurns),
            stores = stores.copy(captures = stores.captures.copy(observations = observations)),
            policy = base.policy.copy(
                stopDrainMs = 0,
                forwardClientAuth = accounts.login == HeadLogin.FORWARDED,
                unknownFieldsOff = {
                    if (shape.leavesOutUnknown) null else SettingPlace("heads.$key.overrides")
                },
            ),
            quotaBundle = quotaFor(quota, pool, budget = accounts.budget ?: NoHeadBudget),
        )
        val relay = if (shape.relayed) PathRelay(URI(provider.baseUrl).port) else null
        val baseUrl = relay?.let { "http://127.0.0.1:${it.port}" } ?: provider.baseUrl
        val auth = pool?.members?.single(PoolAccount::primary)?.auth ?: accounts.login.auth(key)
        val tuned = tuning(key, shape, baseUrl, auth, says.loginCommand)
        val facts = VoiceFacts(says.providerName, local = kind == LOCAL_KIND, zone = LINE_ZONE)
        val serving = serving(build(tuned, log), deps, facts)
        val wiring = HeadWiring(tmp.resolve("perf$suffix.jsonl"), relay, quota, pool) { name ->
            accounts.login(name, primary = false, time)
        }
        return HeadLife(serving, waiter, liveTurns, gate, wiring)
    }

    /** What serves [served]: the gateway's runtime behind the fixture's door, or, for [listeners], a head's own
     *  port. */
    private fun serving(served: Provider, deps: HeadDeps, facts: VoiceFacts): HeadServing {
        if (listens) return ListenerServing(HeadServer(served, listenPort = 0, deps = deps, voiceFacts = facts))
        val runtime = ProviderRuntime(served, deps, facts)
        return GatewayServing(runtime, ScriptedDoor(runtime, deps, served.catalog.discoveryPrefix))
    }

    internal fun tuning(
        key: String,
        shape: HeadShape,
        baseUrl: String,
        auth: RefreshableAuthProvider,
        loginCommand: String,
    ): ProviderTuning =
        ProviderTuning(
            name = ProviderName(key = key, label = key),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-$key--",
                models = listOf(ModelEntry(shape.model, label = "Scripted", contextWindow = CONTEXT_WINDOW)),
                defaultContextWindow = CONTEXT_WINDOW,
            ),
            pinnedModel = shape.model,
            auth = auth,
            locations = ProviderLocations(baseUrl = baseUrl),
            watchdog = WatchdogBudget(shape.firstOutput, shape.budget, shape.progressCap),
            loginCommand = loginCommand,
        )
}

/**
 * Runs [block] against providers served as the gateway serves them, in front of one scripted provider, and stops them
 * all when it ends, even when it was cancelled. A failure to stop never hides the block's own failure: it rides on it
 * as a suppressed exception.
 * [observer] hears what each head observes of its turns, as the daemon's own observer does.
 */
public suspend fun <T> withScriptedHeads(
    tmp: Path,
    time: VirtualTime = VirtualTime(autoAdvance = true),
    sessions: HeadDeps.SessionSeams = HeadDeps.SessionSeams(),
    observer: PerfObserver = NoPerfObserver,
    block: suspend ScriptedHeads.() -> T,
): T {
    val heads = ScriptedHeads(tmp, time, sessions, observer)
    val outcome = runCatching { heads.block() }
    val stopped = runCatching { heads.stop() }
    stopped.exceptionOrNull()?.let { failure -> outcome.exceptionOrNull()?.addSuppressed(failure) }
    return outcome.getOrThrow().also { stopped.getOrThrow() }
}
