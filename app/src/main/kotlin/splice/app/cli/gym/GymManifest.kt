package splice.app.cli.gym

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.app.gym.protocol.HandoffWire
import splice.app.gym.supervisor.GymSupervisorScope
import splice.core.turn.GYM_EPISODE_FIELD
import splice.core.util.JsonScalars
import java.nio.file.Files
import java.nio.file.Path

// why: read at most one extra byte to reject oversized manifests without buffering arbitrary files.
private const val GYM_MANIFEST_BYTES = 1_048_576

private const val EPISODES = "episodes"
private const val IDS = "episode_ids"
private const val ORDINAL = "ordinal"

internal class GymManifest(private val runId: String) {
    private val pins = mutableMapOf<String, ULong?>()

    fun allowList(path: String?, flags: List<String>): GymSupervisorScope.AllowList {
        if (path != null) read(Path.of(path))
        for (flag in flags) {
            val ordinal = if (':' in flag) requireNotNull(HandoffWire.ordinal(flag.substringAfter(':'))) else null
            add(flag.substringBefore(':'), ordinal)
        }
        return GymSupervisorScope.AllowList(runId, pins)
    }

    private fun read(path: Path) {
        val bytes = Files.newInputStream(path).use { it.readNBytes(GYM_MANIFEST_BYTES + 1) }
        require(bytes.size <= GYM_MANIFEST_BYTES) { "Gym manifest exceeds 1 MiB" }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val document = requireNotNull(JsonScalars.strictObjectOrNull(Json, text))
        require(JsonScalars.strIfString(document["run_id"]) == runId) { "Wrong manifest run" }
        val field = if (IDS in document) IDS else EPISODES
        require(document.keys == setOf("run_id", field)) { "Unexpected manifest fields" }
        val entries = requireNotNull(document[field] as? JsonArray)
        require(entries.isNotEmpty()) { "Empty manifest" }
        for (entry in entries) {
            if (field == IDS) {
                add(JsonScalars.strIfString(entry), null)
            } else {
                episode(requireNotNull(entry as? JsonObject))
            }
        }
    }

    private fun episode(entry: JsonObject) {
        val fields = if (ORDINAL in entry) setOf(GYM_EPISODE_FIELD, ORDINAL) else setOf(GYM_EPISODE_FIELD)
        require(entry.keys == fields) { "Unexpected episode fields" }
        val ordinal = if (ORDINAL in entry) requireNotNull(HandoffWire.ordinal(entry[ORDINAL])) else null
        add(JsonScalars.strIfString(entry[GYM_EPISODE_FIELD]), ordinal)
    }

    private fun add(id: String, ordinal: ULong?) {
        require(id !in pins) { "Duplicate episode" }
        pins[id] = ordinal
    }
}
