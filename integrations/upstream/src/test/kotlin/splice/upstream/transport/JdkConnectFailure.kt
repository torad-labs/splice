package splice.upstream.transport

import java.net.ConnectException

/** The JDK client's connect failure: two ConnectExceptions over the link that says what happened. */
internal fun jdkConnectFailure(last: Throwable, message: String? = null): ConnectException =
    ConnectException(message).apply { initCause(ConnectException(message).apply { initCause(last) }) }
