// Native Chat wire, backed by the serving provider's credentials and live pool, not a Messages listener.
package splice.app.server

import splice.core.model.ModelCatalog
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.server.ServedTokens
import splice.dialect.chat.ChatPassthrough
import splice.dialect.chat.PassedChatStream
import splice.server.relay.ChatAsk
import splice.server.relay.ChatEndpoint
import splice.server.relay.ChatServer
import splice.share.relay.StreamEdit
import splice.share.relay.WholeAnswer
import splice.share.relay.WholeEdit
import java.util.concurrent.ConcurrentHashMap

/** The provider's native endpoint, paired with the same live model catalog its runtime reads. */
internal data class NativeChatProvider(val endpoint: ChatEndpoint, val catalog: ModelCatalog)

internal class NativeChatProviders {
    private val providers = ConcurrentHashMap<String, NativeChatProvider>()

    fun register(key: String, provider: NativeChatProvider) {
        providers[key] = provider
    }

    operator fun get(key: String): NativeChatProvider? = providers[key]
}

/** Prices a native Chat turn at the catalog of the scope that served it. */
internal class DaemonTurnPricing {
    fun usd(catalog: ModelCatalog?, model: String, tokens: ServedTokens): Double? {
        if (catalog == null) return null
        val billed = mapOf(
            PerfKeys.IN_TOKENS to tokens.prompt,
            PerfKeys.CACHED_TOKENS to tokens.cached,
            PerfKeys.OUT_TOKENS to tokens.completion,
            PerfKeys.CACHE_WRITE_TOKENS to 0L,
        )
        return TurnPrice(catalog).usd(model, billed)
    }
}

internal fun interface ChatCredentials {
    suspend fun headers(): Map<String, String>
}

internal class DaemonChatServer(base: String, private val credentials: ChatCredentials) : ChatServer {
    private val passthrough = ChatPassthrough()

    override val base: String = base.trimEnd('/')

    override suspend fun headers(): Map<String, String> = credentials.headers()

    override fun chat(sent: ByteArray): ChatAsk {
        val passed = passthrough.request(sent)
        val meter = passed.meter
        if (passed.streamed) {
            return ChatAsk(passed.body, PassedEdit(passed.stream()), reading = meter, model = passed.model)
        }
        // An answer that is no stream goes back as the server gave it, read on its way for the ledger.
        val whole = WholeEdit { body -> WholeAnswer.Given(body).also { meter.whole(body) } }
        return ChatAsk(passed.body, stream = null, whole, meter, passed.model)
    }
}

/** The chat dialect's reading of one relayed stream, as the relay asks for it. */
private class PassedEdit(private val stream: PassedChatStream) : StreamEdit {
    override fun event(event: String): String? = stream.event(event)

    override fun ending(): String? = stream.ending()
}
