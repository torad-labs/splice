package splice.core.server

/** What asking another machine over HTTP came to: what it answered, read, or why it could not be had, in words
 *  naming that machine. A laptop asking a sharing machine or a team's server (ShareHttp.read) and a server asking
 *  its identity provider (server mode's SigninIssuer) all answer this one shape. */
public sealed class RemoteAnswer<out T> {
    public data class Had<T>(val value: T) : RemoteAnswer<T>()

    public data class Refused(val why: String) : RemoteAnswer<Nothing>()

    /** What [next] makes of what was had, or this refusal as it is. */
    public inline fun <R> then(next: (T) -> RemoteAnswer<R>): RemoteAnswer<R> = when (this) {
        is Refused -> this
        is Had -> next(value)
    }
}
