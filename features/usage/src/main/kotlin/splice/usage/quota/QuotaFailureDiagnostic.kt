// What daemon.log says when a quota probe fails. Each known failure maps to a fixed label chosen by its class alone,
// never by Throwable.message or toString(), so payload bytes, URLs and credentials cannot reach the log. Anything
// unclassified goes through SafeFailureText, which withholds the message.
package splice.usage.quota

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException
import splice.core.util.SafeFailureText
import splice.upstream.transport.FailureChain
import java.net.ConnectException
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException
import java.nio.channels.UnresolvedAddressException
import javax.net.ssl.SSLException
import io.ktor.client.network.sockets.SocketTimeoutException as KtorSocketTimeoutException
import java.net.SocketTimeoutException as JdkSocketTimeoutException

internal object QuotaFailureDiagnostic {
    fun describe(failure: Throwable): String =
        FailureChain.links(failure).firstNotNullOfOrNull(::label)
            ?: "${SafeFailureText.render(failure)}${SafeFailureText.site(failure)}"

    private fun label(failure: Throwable): String? = when (failure) {
        is QuotaEndpointRefused -> "HTTP ${failure.status}"
        is ConnectTimeoutException,
        is KtorSocketTimeoutException,
        is HttpRequestTimeoutException,
        is JdkSocketTimeoutException,
        is HttpTimeoutException,
        is TimeoutCancellationException,
        -> "timeout"
        is SSLException -> "TLS error"
        is ConnectException -> "connect failed"
        is UnknownHostException, is UnresolvedAddressException -> "DNS lookup failed"
        is SerializationException -> "JSON parse error"
        else -> null
    }
}
