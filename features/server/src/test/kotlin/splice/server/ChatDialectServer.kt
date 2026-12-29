// A provider that speaks openai-chat, read by the chat dialect itself as the daemon wires it (DaemonChatServer), where
// BoxServer stands in for the dialect: for a test of what the dialect's reading gives the client and the ledger.
package splice.server

import splice.core.server.StreamEdit
import splice.core.server.WholeAnswer
import splice.core.server.WholeEdit
import splice.dialect.chat.ChatPassthrough
import splice.server.relay.ChatAsk
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams

internal class ChatDialectServer(override val base: String) : ChatServer {
    private val passthrough = ChatPassthrough()

    override suspend fun headers(): Map<String, String> = mapOf("Authorization" to "Bearer $BOX_KEY")

    override fun chat(sent: ByteArray): ChatAsk {
        val passed = passthrough.request(sent)
        val meter = passed.meter
        if (!passed.streamed) {
            val whole = WholeEdit { body -> WholeAnswer.Given(body).also { meter.whole(body) } }
            return ChatAsk(passed.body, stream = null, whole, meter, passed.model)
        }
        val stream = passed.stream()
        val edit = object : StreamEdit {
            override fun event(event: String): String? = stream.event(event)

            override fun ending(): String? = stream.ending()
        }
        return ChatAsk(passed.body, edit, reading = meter, model = passed.model)
    }
}

/** The one command `claude-team`, whose provider's server is [box]. */
internal class ChatDialectUpstreams(private val box: ScriptedBox) : HeadUpstreams {
    override fun chat(head: String): ChatServer? = ChatDialectServer(box.base).takeIf { head == "team" }
}
