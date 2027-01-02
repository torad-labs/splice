package splice.share.server

import kotlinx.coroutines.CoroutineDispatcher
import splice.core.server.PROFILE_PATH
import splice.core.server.RemoteAnswer
import splice.core.server.ServerProfile
import splice.share.client.ShareAnswer
import splice.share.client.ShareHttp
import java.net.URI

/** A laptop's ask of a server's profile, with the key it holds or one it was handed. */
internal class ServerProfiles(
    io: CoroutineDispatcher,
    /** The keys this laptop holds, each kept by `splice login <server>`. */
    private val logins: ServerLogins? = null,
) {
    private val http = ShareHttp(io, "is splice running there, with [server] listening at this address?")

    /** What [server] offers this laptop, asked with the key it holds there; null when it holds none, as on a LAN
     *  share, which has no profile. */
    public suspend fun held(server: String): RemoteAnswer<ServerProfile>? = logins?.of(server)?.let { read(server, it) }

    /** What [server] (an origin) offers the holder of [key], or why it could not be had: a key it refuses is said in
     *  the server's own words. */
    public suspend fun read(server: String, key: String): RemoteAnswer<ServerProfile> =
        profile(server, http.get(at(server), key))

    /** [read] on the calling thread (status, doctor). */
    public fun readNow(server: String, key: String): RemoteAnswer<ServerProfile> =
        profile(server, http.getNow(at(server), key))

    private fun at(server: String): URI = URI.create("$server/$PROFILE_PATH")

    private fun profile(server: String, answer: ShareAnswer): RemoteAnswer<ServerProfile> =
        http.read(server, answer, not = "not with a splice server's profile") {
            http.decoded(it, ServerProfile.serializer())
        }
}
