package splice.app.mods.run

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.app.mods.install.InstalledMod
import splice.app.mods.install.InstalledMods
import splice.app.mods.install.ModProject
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

// A new daemon must not repeat the last revision. Leave a bit for increments below JS's safe integer limit.
private const val MOD_REVISION_BITS = 52

internal class ModSurfaceCatalog(private val installed: InstalledMods) {
    private val changes = AtomicLong(Random.nextLong(1L shl MOD_REVISION_BITS))
    val revision: Long get() = changes.get()

    private val roster = MutableStateFlow(revision)
    val rosterChanges = roster.asStateFlow()

    fun invalidate() {
        roster.value = changes.incrementAndGet()
    }

    fun invalidateRows() {
        changes.incrementAndGet()
    }

    // Installation publishes a new record before notifying the runner, even for a same-version reinstall.
    fun current(mod: InstalledMod): Boolean = mod.enabled && installed.find(mod.name)?.record === mod.record
}

/** A capability for one ready Bun process, never a lookup by the name a replacement will inherit. */
internal class ModSurface(
    private val mod: InstalledMod,
    private val loaded: ModLoad.Ready,
    private val exchange: ModExchange,
) {
    val name: String get() = mod.name

    /** The name the mod knows itself by: its manifest's, also for a project package. */
    val server: String get() = mod.server
    val project: ModProject? get() = mod.project
    val manifest: JsonObject get() = mod.manifest
    val tools: JsonArray get() = loaded.tools
    val events: Set<String> get() = loaded.events

    suspend fun request(name: String, payload: JsonObject): JsonElement = exchange.request(name, payload)
}
