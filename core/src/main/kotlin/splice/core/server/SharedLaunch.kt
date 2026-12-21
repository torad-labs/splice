package splice.core.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** One command's launch, as this machine hands it to another: the [machine] it runs on, the [command] and [head] it
 *  is there, its [models], Claude Code's request timeout for it, and where its logins are signed in. [clientModels]
 *  is a head whose client picks its own models (a Claude head, V4-449): the other machine's launch then plants none of
 *  [models] over the person's own settings, as a session here gets none. */
@Serializable
public data class SharedLaunch(
    val machine: String,
    val command: String,
    val head: String,
    val models: SharedModels,
    val timeoutMs: Long,
    val signIn: SharedSignIn,
    val clientModels: Boolean = false,
)

/** LaunchModels on the wire, part for part. */
@Serializable
public data class SharedModels(
    val pinned: String,
    val offered: List<String>,
    val labels: Map<String, String>,
    val window: Long,
    val picker: JsonElement,
    val byTier: Map<String, String> = emptyMap(),
    val candidates: List<String>? = null,
    val overrides: Map<String, String> = emptyMap(),
    val spelled: Map<String, String> = emptyMap(),
    val discoveryPrefix: String = "",
)

/** The [command] that signs the head in on its machine (`claudex login`), and the sign-in's [label]. */
@Serializable
public data class SharedSignIn(val command: String, val label: String)

/** What asking for a launch came to: the launch, or the [status] and [why] it was refused with. */
public sealed class SharedLaunchRead {
    public data class Read(val launch: SharedLaunch) : SharedLaunchRead()

    public data class Refused(val status: Int, val why: String) : SharedLaunchRead()
}
