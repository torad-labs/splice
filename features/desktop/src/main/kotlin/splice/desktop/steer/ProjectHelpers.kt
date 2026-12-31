package splice.desktop.steer

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** One exact Desktop identity. Neither a thread title nor a CLI ID inferred from its local ID is a binding. */
@Serializable
public data class ProjectAddress(val space: String, val target: String, val session: String)

@Serializable
public data class HelperRequest(val action: String, val main: ProjectAddress)

@Serializable
public data class HelperStatus(
    val status: String,
    val thread: String? = null,
    val reason: String? = null,
    val retryAt: Long? = null,
    val threads: List<String> = emptyList(),
    val explicitlyOff: Boolean = false,
)

@Serializable
internal enum class HelperPhase { CREATING, STARTING, WORKING, RINGING, STOPPED, FAILED, PARKED }

@Serializable
internal data class HelperThread(
    val token: String,
    val phase: HelperPhase,
    val target: String? = null,
    val session: String? = null,
    val rotate: Boolean = false,
    val wakes: List<Long> = emptyList(),
) {
    fun park(): HelperThread = copy(token = UUID.randomUUID().toString(), phase = HelperPhase.PARKED)

    fun allowance(now: Long): Long? {
        val hour = wakes.getOrNull(wakes.size - HOURLY_LIMIT)?.plus(1.hours.inWholeMilliseconds)
        val day = wakes.getOrNull(wakes.size - DAILY_LIMIT)?.plus(1.days.inWholeMilliseconds)
        return listOfNotNull(hour, day).maxOrNull()?.takeIf { it > now }
    }

    fun rang(now: Long): HelperThread = copy(
        phase = HelperPhase.RINGING,
        wakes = wakes.filter { it > now - 1.days.inWholeMilliseconds } + now,
    )
}

private const val HOURLY_LIMIT = 60
private const val DAILY_LIMIT = 120
internal val helperRenewAfterMs = 23.hours.inWholeMilliseconds

/** Saved before releasing the helper. A retry of the same report cannot reserve another successor. */
@Serializable
internal data class HelperBell(
    val predecessor: String,
    val token: String,
    val destination: ProjectAddress? = null,
    val id: String? = null,
    val turn: String? = null,
    val forwarded: Boolean = false,
    val choice: Boolean = false,
    val recipientTurn: String? = null,
    val decided: Boolean = false,
) {
    val stepId: String get() = "toolu_splice_card_$token"
}

@Serializable
internal data class ProjectBinding(
    val main: ProjectAddress,
    val worker: HelperThread? = null,
    val bell: HelperBell? = null,
    val renewAt: Long = 0L,
    val parked: HelperThread? = null,
    val enabled: Boolean = true,
) {
    /** A releasing worker can retry its empty reply and wake the main once. Neither is a new request. */
    fun switched(on: Boolean): ProjectBinding {
        val idle = worker?.takeIf { it.target != null }?.park()
        val closing = if (!on && worker?.phase == HelperPhase.WORKING) {
            idle?.target?.let { HelperBell(it, idle.token) }
        } else {
            null
        }
        return copy(enabled = on, worker = idle, bell = closing)
    }

    fun reserve(whenMs: Long, message: ProjectMessage?): ProjectBinding {
        val current = requireNotNull(worker)
        return copy(
            worker = current.rang(whenMs),
            bell = HelperBell(
                requireNotNull(current.target),
                UUID.randomUUID().toString(),
                message?.address(),
                message?.id,
                choice = message?.card?.choice != null,
            ),
        )
    }
}

/** Empty until the management owner explicitly enrolls an individual main. No discovery or enrollment on boot. */
internal class ProjectHelpers(private val directory: Path) {
    private val file = directory.resolve("helpers.json")

    fun read(): List<ProjectBinding> = all().filter { it.enabled }

    fun all(): List<ProjectBinding> {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return emptyList()
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw IOException("Invalid Project helper registry")
        return try {
            Json.decodeFromString<List<ProjectBinding>>(Files.readString(file))
        } catch (failure: SerializationException) {
            HandledFailures.recordTypeOnly("desktop.project.registry", failure)
            throw IOException("Unreadable Project helper registry", failure)
        }
    }

    inline fun <T> edit(block: (MutableList<ProjectBinding>) -> T): T {
        SecureFile.ownerOnlyDirectory(directory)?.let { throw IOException("Project helper privacy: $it") }
        return TopologyFileLock.held(file) {
            val before = all()
            val rows = before.toMutableList()
            val result = block(rows)
            if (rows != before) {
                SecureFile.writeAtomic0600(file, Json.encodeToString(rows))
                FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
                FileChannel.open(directory.parent, StandardOpenOption.READ).use { it.force(true) }
            }
            result
        }
    }

    // The new helper can connect while the main finishes. Update only the matching wake, not the
    // worker snapshot from before the other CLI reported its result.
    fun settle(bell: HelperBell, next: HelperBell?): Boolean = edit { rows ->
        val index = rows.indexOfFirst { it.bell == bell }
        if (index < 0) return@edit false
        rows[index] = rows[index].copy(bell = next)
        true
    }

    /** Compare against the observation made before a potentially slow native call or wait. */
    fun replace(before: ProjectBinding, after: ProjectBinding): Boolean = edit { rows ->
        val at = rows.indexOf(before)
        if (at < 0) return@edit false
        rows[at] = after
        true
    }
}
