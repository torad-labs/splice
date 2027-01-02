// This machine's name as the OS gives it: what a key's device, a relayed turn and a peer address name it by.
package splice.share.server

import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.net.InetAddress

/** Resolves a candidate host name to its addresses, as [InetAddress.getAllByName] does. */
public fun interface HostLookup {
    public operator fun invoke(name: String): Array<InetAddress>
}

/** This machine's name as the OS gives it. */
public class ShareMachine(private val log: LogSink) {
    public fun name(): String = Cancellables.runCatchingCancellable { InetAddress.getLocalHost().hostName }
        .getOrElse { failure ->
            log("[machine] this machine's name could not be read (${SafeFailureText.render(failure)})\n")
            LOCALHOST
        }
}

// What this machine is called when the OS can't say.
internal const val LOCALHOST = "localhost"
