// The files behind a peer's webhook. peer.json names the credentials its URL is pushed with, and each set writes them
// to files of its own, so a helper still pushing to the URL before it never reads the new receiver's bearer, and a set
// that fails before peer.json leaves the old webhook whole. webhook.secret and webhook.bearer hold a copy of the ones in
// use, where docs/peers.md says a receiver's owner finds them.
package splice.sessions.peer.store

import splice.storage.io.SecureFile
import java.nio.file.Files

private const val WEBHOOK_SECRET = "webhook.secret"
private const val WEBHOOK_BEARER = "webhook.bearer"

/** One webhook's credentials: the [secret] its pushes are signed with, and the receiver's [bearer] when it has one. */
internal data class WebhookCredentials(val secret: String, val bearer: String?)

internal class PeerWebhookFiles(private val folder: PeerFolder, private val keys: PeerKeys) {
    // A manager session's rules keep it from any name with webhook.secret or webhook.bearer in it, so both begin so.
    private val credential = Regex("webhook\\.(secret|bearer)(\\.[0-9a-f]+)?")

    /** Writes [credentials] to files of their own, for peer.json to name beside [url]. */
    fun write(name: String, url: String, credentials: WebhookCredentials): PeerFileWebhook {
        val id = keys.webhookId()
        val webhook = PeerFileWebhook(
            url = url,
            enabled = true,
            secretFile = "$WEBHOOK_SECRET.$id",
            bearerFile = credentials.bearer?.let { "$WEBHOOK_BEARER.$id" },
        )
        put(name, webhook.secretFile, credentials.secret)
        webhook.bearerFile?.let { put(name, it, credentials.bearer.orEmpty()) }
        return webhook
    }

    /** Copies [credentials], those of the webhook [set] in peer.json now, to webhook.secret and webhook.bearer, and
     *  removes every credential file but [set]'s and [replaced]'s: a push under way for [replaced] still reads its. */
    fun settle(
        name: String,
        set: PeerFileWebhook,
        replaced: PeerFileWebhook?,
        credentials: WebhookCredentials,
    ): WebhookFiles {
        put(name, WEBHOOK_SECRET, credentials.secret)
        credentials.bearer?.let { put(name, WEBHOOK_BEARER, it) }
        val kept = listOfNotNull(
            WEBHOOK_SECRET,
            WEBHOOK_BEARER.takeIf { credentials.bearer != null },
            set.secretFile,
            set.bearerFile,
            replaced?.secretFile,
            replaced?.bearerFile,
        )
        remove(name, kept)
        return WebhookFiles(folder.dir(name).resolve(WEBHOOK_SECRET), credentials.bearer != null)
    }

    /** Removes every credential file of [name]. */
    fun clear(name: String): Unit = remove(name, kept = emptyList())

    private fun remove(name: String, kept: List<String>) {
        val files = Files.list(folder.dir(name)).use { it.toList() }
        files.filter { file -> file.fileName.toString().let { credential.matches(it) && it !in kept } }
            .forEach(Files::delete)
    }

    private fun put(name: String, file: String, text: String) {
        SecureFile.writeAtomic0600(folder.dir(name).resolve(file), text.trim() + "\n")
    }
}
