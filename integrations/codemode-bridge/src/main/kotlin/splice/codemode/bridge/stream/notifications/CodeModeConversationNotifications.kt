package splice.codemode.bridge.stream.notifications

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.history.notification.CodeModeHistoryNotifications
import splice.codemode.bridge.state.CodeModeTurnIdentity
import splice.codemode.bridge.state.notification.CodeModeNotificationOrigin
import splice.codemode.bridge.state.notification.CodeModeNotificationRecords
import splice.upstream.codemode.CodeModeText
import splice.upstream.codemode.NativeCodeModeHistory
import splice.upstream.codemode.NativeCodeModeNotification
import splice.upstream.codemode.NativeCodeModeNotificationDelivery
import splice.upstream.codemode.NativeCodeModeNotifications
import java.util.IdentityHashMap

/** Native delegates resolve the current exact conversation owner instead of retaining a past HTTP sink. */
internal class CodeModeConversationNotifications(private val records: CodeModeNotificationRecords) {
    private val monitor = Any()
    private val identity = CodeModeTurnIdentity()
    private val history = NativeCodeModeHistory()
    private val owners = IdentityHashMap<CodeModeRunContext, CodeModeNotificationOwner>()
    private val preferred = mutableMapOf<Pair<String, String>, CodeModeNotificationToken>()

    suspend fun open(
        context: CodeModeRunContext,
        history: CodeModeHistoryNotifications? = null,
    ): CodeModeNotificationOwner {
        val owner =
            CodeModeNotificationOwner(
                CodeModeNotificationToken(),
                identity.conversationId(context.turn),
                context,
                currentCoroutineContext().job,
                history,
            )
        synchronized(monitor) {
            check(owners[context] == null) { "Notification request owner was already active" }
            owners[context] = owner
        }
        return owner
    }

    suspend fun close(owner: CodeModeNotificationOwner): Unit = withContext(NonCancellable) {
        owner.retire()
        owner.mutex.withLock {
            synchronized(monitor) {
                if (owners[owner.context] === owner) owners.remove(owner.context)
                preferred.entries.removeIf { it.value === owner.token }
            }
        }
    }

    /** An explicit wait claims subsequent delivery for that cell without changing its original exec identity. */
    fun bind(conversation: String, callId: String, context: CodeModeRunContext) = synchronized(monitor) {
        val owner = owners[context]
        if (owner != null && owner.conversation == conversation) preferred[conversation to callId] = owner.token
    }

    fun receiver(
        record: CodeModeRecord,
        context: CodeModeRunContext,
        conversation: String,
    ): NativeCodeModeNotifications {
        val origin = CodeModeNotificationOrigin(
            record.key,
            record.id,
            record.sessionId,
            conversation,
            record.origin.outerCallId,
        )
        bind(conversation, origin.callId, context)
        return NativeCodeModeNotifications { notification -> receive(origin, notification) }
    }

    private suspend fun receive(
        origin: CodeModeNotificationOrigin,
        received: NativeCodeModeNotification,
    ): NativeCodeModeNotificationDelivery {
        // The client shows, and later sends back, the same text that the model reads.
        val notification = received.copy(text = history.text(received.text))
        if (CodeModeText.trim(notification.text).isEmpty()) return NativeCodeModeNotificationDelivery.Delivered
        val refused = NativeCodeModeNotificationDelivery.Rejected(
            "failed to inject exec notify message for cell ${notification.cellId}: no active turn",
        )
        val owner = if (notification.sessionKey == origin.conversation && notification.callId == origin.callId) {
            select(origin, notification)
        } else {
            null
        }
        return owner?.let { deliver(it, origin, notification, refused) } ?: refused
    }

    private suspend fun deliver(
        owner: CodeModeNotificationOwner,
        origin: CodeModeNotificationOrigin,
        notification: NativeCodeModeNotification,
        refused: NativeCodeModeNotificationDelivery.Rejected,
    ): NativeCodeModeNotificationDelivery {
        var persisted = false
        return try {
            coroutineScope {
                val delivery = currentCoroutineContext().job
                owner.deliveries += delivery
                try {
                    owner.mutex.withLock {
                        if (!owner.active || !owner.job.isActive) return@withLock refused
                        val record = records.append(origin, owner.context.turn.sessionId, notification)
                            ?: return@withLock refused
                        owner.history?.inject(owner.context, record)
                        persisted = true
                        owner.context.link.sink.addTextBlock(notification.text)
                        NativeCodeModeNotificationDelivery.Delivered
                    }
                } finally {
                    owner.deliveries -= delivery
                }
            }
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            // Source injection accepts durable history; a later HTTP owner exit cannot unaccept it.
            if (persisted) NativeCodeModeNotificationDelivery.Delivered else refused
        }
    }

    private fun select(
        origin: CodeModeNotificationOrigin,
        notification: NativeCodeModeNotification,
    ): CodeModeNotificationOwner? =
        synchronized(monitor) {
            val candidates = owners.values.filter {
                it.conversation == notification.sessionKey && it.context.turn.sessionId == origin.sessionId &&
                    it.active && it.job.isActive
            }
            candidates.firstOrNull { it.token === preferred[notification.sessionKey to notification.callId] }
                ?: candidates.singleOrNull()
        }
}
