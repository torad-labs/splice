package splice.desktop.steer

import kotlinx.serialization.Serializable
import splice.desktop.catalog.DesktopEffort
import splice.desktop.catalog.DoorCatalog

/** A change names either a particular native turn or the revision of the chat's picker it replaces. */
@Serializable
public data class ProjectControl(
    val action: String,
    val chat: ProjectAddress,
    val id: String = "",
    val turn: String? = null,
    val version: Long = 0,
    val model: String? = null,
    val effort: String? = null,
    val signature: String = "",
) {
    internal fun fields(): List<String> = listOf(
        "splice-project-control/v1", action, chat.space, chat.target, chat.session,
        id, turn.orEmpty(), version.toString(), model.orEmpty(), effort.orEmpty(),
    )

    internal fun valid(verifier: SignedSteerVerifier): Boolean {
        if (!verifier.isValidId(chat.space) || !verifier.isValidId(chat.session)) return false
        if (action != "status" && !verifier.isValidId(id)) return false
        val noPick = model == null && effort == null
        val picker = turn == null && version >= 0
        return when (action) {
            "status" -> id.isEmpty() && turn == null && noPick
            "stop" -> !turn.isNullOrBlank() && noPick && version == 0L
            "set" -> picker && !model.isNullOrBlank() && effort?.isBlank() != true
            "reset" -> picker && noPick
            else -> false
        }
    }

    internal fun offered(catalog: DoorCatalog): Boolean {
        val row = catalog.desktop.firstOrNull { entry ->
            entry.desktopId == model || entry.rows.any { entry.pickerId(it) == model }
        } ?: return false
        return effort == null || (effort in DesktopEffort.levels && effort in row.fact.reasoningLevels)
    }
}

@Serializable
public data class ProjectPick(val model: String, val effort: String? = null)

/** Actual routed request, not an echo of a picker press or a gateway-only helper response. */
@Serializable
public data class ProjectRun(val turn: String, val model: String, val upstream: String, val effort: String? = null)

@Serializable
public data class ProjectStop(val id: String, val turn: String, val status: String)

@Serializable
public data class ProjectControlStatus(
    val status: String,
    val version: Long,
    val turn: String? = null,
    val selection: ProjectPick? = null,
    val observed: ProjectRun? = null,
    val stop: ProjectStop? = null,
) : ProjectResult()

/** Only the latest picker revision and the last Stop for this exact Desktop identity are needed across handover. */
@Serializable
internal data class ProjectControlState(
    val chat: ProjectAddress,
    val version: Long = 0L,
    val choice: ProjectControl? = null,
    val observed: ProjectRun? = null,
    val stop: ProjectStop? = null,
) {
    val pick: ProjectPick? get() = choice?.model?.let { ProjectPick(it, choice.effort) }

    fun receipt(turn: String?, status: String): ProjectControlStatus =
        ProjectControlStatus(status, version, turn, pick, observed, stop)
}
