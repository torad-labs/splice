package splice.core.server

import kotlinx.serialization.Serializable

/** What `GET /` answers: this machine and the commands it offers. */
@Serializable
public data class ShareInfo(val machine: String, val commands: List<ShareOffer>)

/** One offered command: what an address names it by, its head, whether it runs now, its models and its logins. */
@Serializable
public data class ShareOffer(
    val command: String,
    val head: String,
    val running: Boolean,
    val models: List<String>,
    val logins: List<String>,
)

/** The path segment, after a command's name, that roots its head's API: a turn is a request under it. */
public const val HEAD_API_ROOT: String = "v1"

/** The path segment, after a command's name, that answers what a launch of that command needs. */
public const val HEAD_LAUNCH_ROUTE: String = "launch"
