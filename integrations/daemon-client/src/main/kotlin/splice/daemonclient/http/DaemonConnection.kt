package splice.daemonclient.http

import java.net.HttpURLConnection
import java.net.URI

/** Local connections and quick liveness checks should return promptly. A command reading the
 *  daemon's state can wait for a busy daemon to produce its answer once the connection is open. */
internal object DaemonConnection {
    const val LIVENESS_TIMEOUT_MS = 400
    const val STATUS_TIMEOUT_MS = 3_000

    fun open(url: String, readTimeoutMs: Int, method: String = "GET", bearer: String? = null): HttpURLConnection {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        connection.connectTimeout = LIVENESS_TIMEOUT_MS
        connection.readTimeout = readTimeoutMs
        return connection
    }
}
