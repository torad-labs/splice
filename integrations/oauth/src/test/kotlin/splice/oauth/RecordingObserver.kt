package splice.oauth

import kotlinx.coroutines.CompletableDeferred

/** The console's side of a sign-in: keeps what the flow announced. */
internal class RecordingObserver : LoginObserver {
    private val announcement = CompletableDeferred<LoginAnnouncement>()

    override fun announced(detail: LoginAnnouncement) {
        announcement.complete(detail)
    }

    suspend fun awaitAnnouncement(): LoginAnnouncement = announcement.await()
}
