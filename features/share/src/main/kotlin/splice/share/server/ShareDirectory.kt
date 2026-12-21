// NEW: LAN share (docs/specs/lan-share.md). What a sharing machine offers, as its `GET /` answers it: the commands
// `splice share status` prints on the server, and `splice remote` checks an address against and lists on a node. A
// server-mode server (docs/specs/server-mode.md) offers the same to a key holder, so the ask carries this laptop's key
// for it when `splice login` signed in there.
package splice.share.server

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.JsonObject
import splice.core.server.HEAD_LAUNCH_ROUTE
import splice.core.server.RemoteAnswer
import splice.core.server.ShareInfo
import splice.core.topology.DOOR_SEGMENT
import splice.share.client.ShareHttp
import java.net.URI

public class ShareDirectory(
    io: CoroutineDispatcher,
    /** The key this laptop holds for a server, which a server-mode server needs to answer at all (F2). */
    private val logins: ServerLogins? = null,
) {
    private val http = ShareHttp(io)

    /** What [server] (`http://devbox.lan:3097`) offers, or why it could not be had, in words naming it. Only a
     *  server-mode server answers 401 (a LAN share holds no identity): its key is missing, expired or revoked, so the
     *  refusal says how to sign in. */
    public suspend fun read(server: String): RemoteAnswer<ShareInfo> = http.read(
        server,
        http.get(URI.create("$server/"), logins?.of(server)),
        not = "not as a machine sharing splice commands",
        unauthorized = "; sign in there first: splice login $server",
    ) { http.decoded(it, ShareInfo.serializer()) }

    /** What [server]'s door (door-network) launches `claude` with, or why it could not be had: a machine on an older
     *  splice, or a team server, answers no door. */
    public suspend fun door(server: String): RemoteAnswer<SharedDoorLaunch> = http.read(
        server,
        http.get(URI.create("$server/$DOOR_SEGMENT/$HEAD_LAUNCH_ROUTE")),
        not = "not as a machine whose door is on its network",
    ) { http.decoded(it, SharedDoorLaunch.serializer()) }

    /** The models [server]'s door lists (door-network, decision 1: the list a team's door gives, DoorCatalog's
     *  discovery), as it answered them, or why they could not be had. `splice desktop on --door` writes them into
     *  Claude (Splice)'s configuration (decision 6). */
    public suspend fun doorModels(server: String): RemoteAnswer<JsonObject> = http.read(
        server,
        http.get(URI.create("$server/$DOOR_SEGMENT/$DOOR_MODELS_ROUTE")),
        not = "not with the list of its door's models",
    ) { http.decoded(it, JsonObject.serializer()) }
}

// Where a door lists its models, under the door's own path.
private const val DOOR_MODELS_ROUTE = "v1/models"
