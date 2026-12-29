package splice.desktop.steer

import splice.core.config.UserHome
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val CHAT_PREFIX = 8

internal enum class CardState(val wire: String) {
    OPEN("open"),
    DESK("answered_at_desk"),
    ANSWERED("answered"),
    WITHDRAWN("withdrawn"),
    CHANGED("card_changed"),
    UNAVAILABLE("card_unavailable"),
}

/** Build each chat's index before it is queued. The native wake can check new bytes but must never
 * wait for a rebuild or authorize a close from an index whose file was replaced. */
internal class ProjectDecisions(private val paths: SignedSteerPaths) {
    private val histories = ConcurrentHashMap<Path, History>()

    fun inspect(message: ProjectMessage): CardState? = lookup(message) { it.inspect(message) }

    fun latest(message: ProjectMessage): CardState? = lookup(message) { it.latest(message) }

    private inline fun lookup(message: ProjectMessage, read: (History) -> CardState): CardState? {
        if (message.card == null) return null
        return try {
            val file = paths.projectFile(message.target) ?: return CardState.UNAVAILABLE
            val chat = file.resolveSibling(message.target.removePrefix("local_").take(CHAT_PREFIX))
            val transcript = chat.resolve(UserHome.CLAUDE_DIR).resolve("projects/session/${message.session}.jsonl")
            val history = histories.computeIfAbsent(transcript) {
                History(DecisionLog(it, message.target), DecisionLog(chat.resolve("audit.jsonl"), message.target))
            }
            read(history)
        } catch (failure: IOException) {
            HandledFailures.recordTypeOnly("desktop.project.card", failure)
            CardState.UNAVAILABLE
        }
    }

    private class History(private val transcript: DecisionLog, private val audit: DecisionLog) {
        private val rebuild = ReentrantLock()

        fun inspect(message: ProjectMessage): CardState {
            refresh(message)?.let { return it }
            return rebuild.withLock {
                refresh(message) ?: load(message)
            }
        }

        fun latest(message: ProjectMessage): CardState = refresh(message) ?: CardState.UNAVAILABLE

        private fun load(message: ProjectMessage): CardState {
            val disk = transcript.attributes()
            val live = audit.attributes()
            transcript.update(disk, audit.facts)
            audit.update(live, transcript.facts)
            return if (disk == null) CardState.UNAVAILABLE else result(message)
        }

        @Synchronized
        private fun refresh(message: ProjectMessage): CardState? {
            if (rebuild.isLocked && !rebuild.isHeldByCurrentThread) return null
            val disk = transcript.attributes() ?: return null
            val live = audit.attributes()
            if (transcript.needsScan(disk) || audit.needsScan(live)) return null
            transcript.update(disk, audit.facts)
            audit.update(live, transcript.facts)
            return result(message)
        }

        private fun result(message: ProjectMessage): CardState {
            val card = requireNotNull(message.card)
            val logs = listOf(transcript.facts, audit.facts)
            val address = message.address()
            val ask = logs.asSequence().flatMap { it.questions.asSequence() }
                .firstOrNull { card.matches(address, it.key) } ?: return CardState.UNAVAILABLE
            if (logs.none { ask.key in it.successful }) return CardState.UNAVAILABLE
            if (!card.accepts(ask.value, message.text)) return CardState.CHANGED
            val press = DesktopPress().id(message.target, ask.key)
            if (logs.any { press in it.pressed }) return CardState.DESK
            return logs.asSequence().flatMap { it.closes.asSequence() }
                .firstOrNull { close -> close.value.first == card.id && logs.any { close.key in it.successful } }
                ?.value?.second ?: CardState.OPEN
        }
    }
}
