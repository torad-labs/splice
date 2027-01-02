// NEW: gateway-only, the rest of slice a. What a test that used to build a head's own listener builds instead: one
// provider served the way the gateway serves it, a ProviderRuntime behind a loopback door (ScriptedDoor), read through
// the same Head the control plane reads a gateway's provider by. It takes what HeadServer took less the port, so a test
// changes one name and keeps what it asserts. The door answers a turn and a token count and nothing else: a head's own
// /health, /v1/models and key check were its listener's and have no place here.
package splice.head

import splice.core.failure.HeadVoice
import splice.core.failure.VoiceFacts
import splice.core.head.CompactionHold
import splice.core.head.Head
import splice.core.head.HeldSayings
import splice.core.head.RateLimitHealth
import splice.core.topology.ForwardHeaders
import splice.head.scripted.ScriptedDoor
import splice.head.usage.CompareSends
import splice.head.usage.ProviderReplyObserver
import splice.upstream.Provider

public class GatewayHead private constructor(
    private val runtime: ProviderRuntime,
    private val door: ScriptedDoor,
) : Head by runtime.head {
    public constructor(
        provider: Provider,
        deps: HeadDeps,
        voiceFacts: VoiceFacts = VoiceFacts(),
        forwarded: ForwardHeaders = ForwardHeaders(emptyList()),
    ) : this(ProviderRuntime(provider, deps, voiceFacts, forwarded), deps, provider.catalog.discoveryPrefix)

    private constructor(runtime: ProviderRuntime, deps: HeadDeps, prefix: String) :
        this(runtime, ScriptedDoor(runtime, deps, prefix))

    /** The door's port: where a test's client sends this provider's turns. */
    override val port: Int get() = door.port

    override val compactionHold: CompactionHold get() = runtime.compactionHold

    /** As a head's listener declared them: never absent. */
    override val heldSayings: HeldSayings get() = checkNotNull(runtime.head.heldSayings)

    override fun rateLimitSnapshot(): RateLimitHealth = checkNotNull(runtime.head.rateLimitSnapshot())

    internal val compactionReplay get() = runtime.compactionReplay

    internal val voice: HeadVoice get() = runtime.voice

    public val providerReplies: ProviderReplyObserver get() = runtime.providerReplies

    public val compareSends: CompareSends get() = runtime.compareSends

    override suspend fun start() {
        runtime.open()
        door.start()
        awaitListening(door.port)
    }

    /** The gateway restarts no provider in place; what a restart ends is proven by the daemon's own (ScriptedHeads). */
    override suspend fun restart(): Unit = error("a provider the gateway serves is not restarted in place")

    /** As the daemon stops: the runtime first, which cuts what still runs and writes its books, then the listener. */
    override suspend fun stop() {
        try {
            runtime.stop()
        } finally {
            door.stop()
        }
    }
}
