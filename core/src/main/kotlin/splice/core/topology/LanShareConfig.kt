// `[remote.<command>]` in splice.toml: a command this machine runs on another machine's splice. A remote command holds
// the server's address and nothing else: no credential, no token and no copy of the server's models. What the address
// names (the head, which of the server's logins, which models) the server reads back from it and applies.
// `[share]`, the table that opened an unkeyed listener for such machines, is retired with share mode: it is read only
// so a file that still has it is told so (RetiredShare).
// door-sessions (Nov 20, 2026): LaunchDoors reads which door a launch's base URL names, this machine's or the one a
// `[remote.<command>]` address names, in one place, so the launch record (`splice record-launch`) and the session's row
// (ProcessEnvironment.route) can never disagree. This machine's door is the control port at /door or /desktop.
package splice.core.topology

import kotlinx.serialization.Serializable
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** `[share]` as an older file wrote it. Share mode is removed: no listener opens on it and no machine is admitted by
 *  its address. The table still decodes, with the three keys it had, so a start names it by key path and says what
 *  replaces it (TopologyChecks.retiredShare) instead of calling it a table splice never knew. Nothing else reads it. */
@Serializable
public data class RetiredShare(
    val enabled: Boolean = false,
    val port: Int = SHARE_DEFAULT_PORT,
    val hostnames: List<String> = emptyList(),
)

/** `[remote.<command>]`: a command this machine runs as Claude Code pointed at another machine's head, by [url], the
 *  address that machine serves it at, with `auth=` and `models=` when the person chose them; and the
 *  context [window] this machine pinned for it (`splice remote set <command> --window N`, server mode F7), which its
 *  launch takes in place of the server's; null takes the server's. */
@Serializable
public data class RemoteConfig(val url: String, val window: Long? = null)

/** A remote command's address, read: the [server] (`http://devbox.lan:3097`), the [head] it runs there, the
 *  server's login [auth] names, and the [models] the command is shown (empty: every model the head has). */
public data class RemoteAddress(val server: String, val head: String, val auth: String?, val models: List<String>) {
    /** Where the server takes this command's turns, as a base URL Claude Code can be given: Claude Code appends its own
     *  paths to it as text, so the login rides in the path (`/claudex/@work`), never in a query. */
    val turns: String get() = "$server/$head" + auth?.let { "/@$it" }.orEmpty()

    /** The machine [server] names (`devbox.lan`, `192.168.1.50`), as said to the person. */
    val host: String get() = RemoteAddresses.hostOf(server)

    /** Whether this address names another machine's door rather than one of its commands. */
    val door: Boolean get() = head == DOOR_SEGMENT
}

/** What reading a remote command's address came to. */
public sealed class RemoteAddressRead {
    public data class Read(val address: RemoteAddress) : RemoteAddressRead()

    /** Not an address a remote command can run on: [why] says what is wrong with it, without repeating it. */
    public data class Refused(val why: String) : RemoteAddressRead()
}

/** Reads the addresses `[remote.<command>] url` holds: `http://<server>/<head>`, with `auth=<login>` and
 *  `models=<id>,<id>` as its only query. Anything else is refused with why, so a typo is said when the address is
 *  written, never found out as a launch that runs on the wrong login or shows the wrong models. */
public object RemoteAddresses {
    private val headName = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    // The login label shape `splice login --label` accepts (AccountSelection).
    private val loginLabel = Regex("^[a-z0-9][a-z0-9._-]{0,47}$")
    private val modelId = Regex("^[^\\s,]+$")

    /** The machine a [server] that [read] produced (`http://devbox.lan:3097`) names, without the brackets of an IPv6
     *  literal. */
    public fun hostOf(server: String): String = URI.create(server).host?.removeSurrounding("[", "]") ?: server

    /** What is wrong with [text] as the address of a whole server (`http://devbox.lan:3443`), or null when nothing
     *  is: a joined gateway is named by its server alone, with no command, login or models after it. */
    public fun serverRefusal(text: String): String? {
        val uri = parsed(text) ?: return NOT_AN_ADDRESS
        val more = uri.rawPath.orEmpty().trim('/').isNotEmpty() || uri.rawQuery != null || uri.rawFragment != null
        return serverProblem(uri) ?: "it must name the server alone, as in $EXAMPLE_GATEWAY".takeIf { more }
    }

    public fun read(text: String): RemoteAddressRead {
        val uri = parsed(text) ?: return refused(NOT_AN_ADDRESS)
        // A % that starts no escape (IllegalArgumentException, URLDecoder's own) is refused as that.
        val params = Cancellables.runCatchingCancellable { query(uri.rawQuery.orEmpty()) }.getOrElse { failure ->
            HandledFailures.record("remote_addresses.decode_query", failure)
            return refused("its query has a % that starts no escape")
        }
        val why = serverProblem(uri) ?: pathProblem(uri) ?: queryProblem(params)
        return if (why != null) refused(why) else RemoteAddressRead.Read(address(uri, params))
    }

    /** [text] as a URI, or null when it is none. URI.create, not the constructor: its parse failure is an
     *  IllegalArgumentException, which is caught here. */
    private fun parsed(text: String): URI? = Cancellables.runCatchingCancellable { URI.create(text.trim()) }
        .onFailure { HandledFailures.record("remote_addresses.parse_uri", it) }
        .getOrNull()

    /** What is wrong with the server [uri] names, or null when nothing is. */
    private fun serverProblem(uri: URI): String? = when {
        uri.scheme?.lowercase() !in setOf("http", "https") -> "it must start with http:// or https://"
        uri.isOpaque || uri.host == null -> "it names no server"
        uri.rawUserInfo != null -> "it must not carry a user or a password"
        uri.port != -1 && uri.port !in validPortRange -> "its port is outside 1-65535"
        else -> null
    }

    /** What is wrong with what follows the server, before the query, or null when nothing is. */
    private fun pathProblem(uri: URI): String? = when {
        uri.rawFragment != null -> "it must not end in a #fragment"
        !headName.matches(head(uri)) -> "its path must be the one command the server offers, as in $EXAMPLE"
        else -> null
    }

    /** What is wrong with the query's [params], or null when nothing is. */
    private fun queryProblem(params: Map<String, List<String>>): String? {
        val repeated = params.filterValues { it.size > 1 }.keys.firstOrNull()
        val unknown = params.keys - setOf(SHARE_AUTH_PARAM, SHARE_MODELS_PARAM)
        val auth = params[SHARE_AUTH_PARAM]?.firstOrNull()
        val models = params[SHARE_MODELS_PARAM]?.firstOrNull()?.split(',')
        return when {
            unknown.isNotEmpty() -> "only auth= and models= may follow the command"
            repeated != null -> "it names $repeated= more than once"
            auth != null && !loginLabel.matches(auth) -> "auth= must name one of the server's logins"
            models != null && !models.all(modelId::matches) -> "models= must list model ids, separated by commas"
            else -> null
        }
    }

    /** [uri] read, once neither check found a problem. */
    private fun address(uri: URI, params: Map<String, List<String>>): RemoteAddress {
        val models = params[SHARE_MODELS_PARAM]?.single()?.split(',')?.distinct().orEmpty()
        val auth = params[SHARE_AUTH_PARAM]?.single()
        return RemoteAddress("${uri.scheme}://${uri.rawAuthority}", head(uri), auth, models)
    }

    private fun head(uri: URI): String = uri.rawPath.orEmpty().removePrefix("/")

    /** Each query name with every value it was given, decoded. */
    private fun query(raw: String): Map<String, List<String>> = raw.split('&').filter { it.isNotEmpty() }
        .map { pair -> decode(pair.substringBefore('=')) to decode(pair.substringAfter('=', "")) }
        .groupBy({ it.first }, { it.second })

    private fun decode(part: String): String = URLDecoder.decode(part, StandardCharsets.UTF_8)

    private fun refused(why: String): RemoteAddressRead = RemoteAddressRead.Refused(why)
}

/** The first LAN-share build's relays (2026-10-22 to 24) left in a node's file: each head whose provider that build
 *  wrote with `forward_client_identity`, an api-key passthrough to the server's old route, its share token in
 *  keys.toml. This build runs no such relay. Boot names each one, and `splice remote add` replaces one under its own
 *  name. */
public object RetiredRelays {
    /** The relay heads in [topology], by key. */
    public fun of(topology: Topology): Map<String, HeadConfig> = topology.heads.filter { (_, head) ->
        topology.providers[head.provider]?.quirks?.forwardClientIdentity == true
    }

    /** [topology] without the relay [heads] and each provider no other head is left on. */
    public fun without(topology: Topology, heads: Set<String>): Topology {
        val kept = topology.heads - heads
        val used = kept.values.map { it.provider }.toSet()
        val gone = heads.mapNotNull { topology.heads[it]?.provider }.filterNot { it in used }.toSet()
        return topology.copy(heads = kept, providers = topology.providers - gone)
    }
}

/** The query param a remote command's address names the server's login in: `?auth=work`. */
public const val SHARE_AUTH_PARAM: String = "auth"

/** The query param a remote command's address lists the models it shows in: `?models=gpt-5.5,gpt-5.4`. */
public const val SHARE_MODELS_PARAM: String = "models"

/** The word a node's Claude Code is given as its auth token. It opens nothing: the server signs every turn with its
 *  own logins, and its listener drops whatever a request carries. The launch shim (splice-launch, drop_own_token)
 *  names the same word, so a launch from inside a node's session never inherits it. The relay hands it to a head that
 *  takes the caller's own login, whose pool puts one of the server's logins in its place, and such a head never sends
 *  it upstream (CallerCredential.nodeWord). */
public const val SHARE_NODE_TOKEN: String = "splice-lan"

private const val EXAMPLE = "http://devbox.lan:3097/claudex"
private const val EXAMPLE_GATEWAY = "http://devbox.lan:3443"
private const val NOT_AN_ADDRESS = "it is not an address"

/** The port a share listener answered on when its file named none: what a `[remote.<command>]` address that names no
 *  port is read with, for a machine still on a build that has one. */
public const val SHARE_DEFAULT_PORT: Int = 3097

/** The two paths this machine's door is answered at on the control port, one door either way: `/door`, the one every
 *  launch is given, and `/desktop`, which a Claude Desktop or a `claude` session set up before it still holds. They
 *  mirror DaemonDesktop's DOOR_PATH and DESKTOP_PATH, which core cannot import: change them together. */
private val LOCAL_DOOR_PATHS = listOf("/door", "/desktop")

/** The word a machine's door is named by: the head a `[remote.<command>]` address names when it points at another
 *  machine's door, and the route a session on a door has. No head key may take it. */
public const val DOOR_SEGMENT: String = "door"

/** A launch on a door: the [command] it was started as, the door's [address] its Claude Code sends its turns to, and
 *  the [machine] that serves it, as its address names it; null for this machine's own door. */
public data class LaunchDoor(val command: String, val address: String, val machine: String?)

/** The doors a splice.toml knows: this machine's own, on [controlPort] (resolved as the CLI resolves it), and each of
 *  its [remote] commands whose address is another machine's door. */
public class LaunchDoors(private val remote: Map<String, RemoteConfig>, private val controlPort: Int) {
    /** This machine's door at each path it is answered on: a launch holds one of them, and either is the door. */
    private val local: Set<String> = LOCAL_DOOR_PATHS.mapTo(HashSet()) { "http://127.0.0.1:$controlPort$it" }

    /** The door [baseUrl] names for a launch started as [command], or null when it names none. This machine's door is
     *  the door whatever the command; another machine's is only the one [command]'s `[remote.<command>]` names. */
    public fun of(command: String, baseUrl: String): LaunchDoor? = when {
        command.isBlank() -> null
        baseUrl.trimEnd('/') in local -> LaunchDoor(command, baseUrl.trimEnd('/'), null)
        else -> remote(command, baseUrl)?.takeIf { it.door }?.let { LaunchDoor(command, baseUrl, it.host) }
    }

    /** [command]'s `[remote.<command>]` address, read, when it sends its turns to [baseUrl] (the one its launch
     *  planted): another machine's door or one of its commands. The one reader of such an address at a base URL. */
    public fun remote(command: String, baseUrl: String): RemoteAddress? {
        val read = remote[command]?.let { RemoteAddresses.read(it.url) } as? RemoteAddressRead.Read
        return read?.address?.takeIf { it.turns == baseUrl }
    }
}
