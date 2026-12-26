package splice.mods.run

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.mods.install.InstalledMod
import splice.mods.install.InstalledMods
import splice.mods.install.ModProject
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

// A new daemon must not repeat the last revision. Leave a bit for increments below JS's safe integer limit.
private const val MOD_REVISION_BITS = 52

internal class ModSurfaceCatalog(private val installed: InstalledMods) {
    private val changes = AtomicLong(Random.nextLong(1L shl MOD_REVISION_BITS))
    public val revision: Long get() = changes.get()

    private val roster = MutableStateFlow(revision)
    public val rosterChanges = roster.asStateFlow()

    public fun invalidate() {
        roster.value = changes.incrementAndGet()
    }

    public fun invalidateRows() {
        changes.incrementAndGet()
    }

    // Installation publishes a new record before notifying the runner, even for a same-version reinstall.
    public fun current(mod: InstalledMod): Boolean = mod.enabled && installed.find(mod.name)?.record === mod.record
}

/** A capability for one ready Bun process, never a lookup by the name a replacement will inherit. */
public class ModSurface internal constructor(
    private val mod: InstalledMod,
    private val loaded: ModLoad.Ready,
    private val exchange: ModExchange,
) {
    public val name: String get() = mod.name

    /** The name the mod knows itself by: its manifest's, also for a project package. */
    public val server: String get() = mod.server
    public val project: ModProject? get() = mod.project
    public val manifest: JsonObject get() = mod.manifest
    public val tools: JsonArray get() = loaded.tools
    public val events: Set<String> get() = loaded.events

    public suspend fun request(name: String, payload: JsonObject): JsonElement = exchange.request(name, payload)
}
