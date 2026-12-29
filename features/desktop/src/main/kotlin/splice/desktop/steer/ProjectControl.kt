package splice.desktop.steer

import kotlinx.serialization.Serializable
import splice.desktop.catalog.DesktopEffort
import splice.desktop.catalog.DoorCatalog

internal const val PROJECT_STOPPING = "stopping"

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
        val ids = listOfNotNull(chat.space, chat.session, id.takeUnless { action == "status" })
        return ids.all(verifier::isValidId) && validShape()
    }

    private fun validShape(): Boolean =
        when (action) {
            "status" -> id.isEmpty() && turn == null && noPick
            "stop" -> !turn.isNullOrBlank() && noPick && version == 0L
            "set", "reset" -> validPick()
            else -> false
        }

    private val noPick: Boolean get() = model == null && effort == null

    private fun validPick(): Boolean {
        if (turn != null || version < 0) return false
        return if (action == "reset") noPick else !model.isNullOrBlank() && effort?.isBlank() != true
    }

    internal fun offered(catalog: DoorCatalog): Boolean {
        val row = catalog.desktop.firstOrNull { entry ->
            entry.desktopId == model || entry.rows.any { it.model == model || entry.pickerId(it) == model }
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
public data class ProjectStop(val id: String, val turn: String, val status: String, val requestedAt: Long) {
    internal fun report(now: Long): ProjectStop {
        val stale = status == PROJECT_STOPPING && now - requestedAt >= RECEIPT_WAIT_MS
        return if (stale) copy(status = "unknown") else this
    }
}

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
