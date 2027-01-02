package splice.mods

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.mods.grant.ModWall
import splice.mods.handover.MOD_HANDOVER_DROPPED
import splice.mods.install.BUN_NOT_FOUND
import splice.mods.install.InstalledMod
import splice.mods.install.InstalledMods
import java.nio.file.Path

internal const val MOD_RUNTIME_STATE_FIELD: String = "state"
internal const val MOD_MISSING_FIELD: String = "missing"

/** The catalog carries the declaration unmodified, alongside current process state. */
public class ModRows(private val mods: InstalledMods) {
    public fun all(): JsonObject = buildJsonObject {
        val allMods = mods.all().sortedBy(InstalledMod::name)
        mods.rosterWarning?.let { put("rosterError", it) }
        val dropped = mods.runtime.handoverDropped
        if (dropped > 0) put(MOD_HANDOVER_DROPPED, dropped)
        putJsonArray("mods") { allMods.forEach { add(row(it)) } }
    }

    public fun row(mod: InstalledMod): JsonObject {
        val reported = mods.runtime.of(mod.name)
        val bun = reported?.diagnostics?.bunPath ?: mods.bun.forRun(mod.bunPath)?.toString()
        val runtime = status(mod, reported, bun)
        return buildJsonObject {
            mod.manifest.forEach { (key, value) -> put(key, value) }
            // A trusted project's mod is listed under the daemon's name for it, with the folder it serves.
            mod.project?.let {
                put("name", mod.name)
                put("project", it.root.toString())
            }
            entry(mod).putInto(this)
            put("enabled", mod.enabled)
            put("linked", mod.linked)
            if (mod.linked) put("linkedPath", mod.root.toString())
            put("source", mod.source)
            put("hashChecked", !mod.linked)
            put(MOD_RUNTIME_STATE_FIELD, runtime.state.wire)
            put("failed", runtime.state == ModRuntimeState.FAILED)
            put("dropped", runtime.dropped)
            put("bunPath", bun ?: mod.bunPath)
            runtime.why?.let { put("why", it) }
            runtime.pid?.let { put("pid", it) }
            if (mod.linked) put("linkNotice", "Linked files are not hash-checked.")
            putDiagnostics(this, runtime)
            putGrants(this, mod, runtime)
        }
    }

    /** What the mod was granted, and each capability it uses and lacks, with how to grant it. */
    private fun putGrants(out: JsonObjectBuilder, mod: InstalledMod, runtime: ModRuntime) = with(out) {
        val granted = mods.grants.of(mod)
        putJsonArray("granted") { granted.sorted().forEach { add(it) } }
        putJsonArray(MOD_MISSING_FIELD) {
            ModWall(granted).missing(mod.name, runtime.loaded?.uses.orEmpty()).forEach { offer ->
                addJsonObject {
                    put("capability", offer.capability)
                    putJsonArray("uses") { offer.uses.forEach { add(it) } }
                    put("text", offer.text)
                    put("command", offer.command)
                }
            }
        }
    }

    /** What the mod shares with every other kind of extension: it runs in its own Bun process, and its manifest is
     *  the copy `splice mod install` made, the author's folder, or a folder dropped into a mods folder. */
    private fun entry(mod: InstalledMod): ExtensionEntry {
        val dropped = mod.generation != null
        val manifest = (if (dropped) Path.of(mod.source) else mod.root).resolve(MOD_MANIFEST_PATH).toString()
        val project = mod.project?.root?.toString()
        val (place, note) = when {
            project != null -> ExtensionPlace.PROJECT to "project $project"
            dropped -> ExtensionPlace.MODS_FOLDER to "mods folder"
            mod.linked -> ExtensionPlace.LINKED to "linked"
            else -> ExtensionPlace.INSTALLED to "installed copy"
        }
        val declared = ExtensionDeclared(place, "$manifest ($note)", manifest, project = project)
        return ExtensionEntry(ExtensionKind.MOD, mod.name, ExtensionRuntime.TS, declared)
    }

    private fun putDiagnostics(out: JsonObjectBuilder, runtime: ModRuntime) = with(out) {
        val diagnostics = runtime.diagnostics
        put("droppedByEvent", JsonObject(diagnostics.droppedByEvent.mapValues { JsonPrimitive(it.value) }))
        put("droppedTransport", diagnostics.droppedTransport)
        put("droppedLogLines", diagnostics.droppedLogLines)
        put("restartsInWindow", diagnostics.restartsInWindow)
        diagnostics.lastError?.let { put("lastError", it) }
        runtime.loaded?.let { load ->
            put("notice", load.notice)
            put("bunVersion", load.bunVersion)
            putJsonArray("served") { load.served.sorted().forEach { add(it) } }
            putJsonArray("refused") { load.refused.forEach { add(it) } }
            putJsonArray("declaredNotServed") { load.declaredNotServed.forEach { add(it) } }
        }
    }

    private fun status(mod: InstalledMod, reported: ModRuntime?, bun: String?): ModRuntime = when {
        reported?.state == ModRuntimeState.FAILED && reported.pid != null -> reported
        !mod.enabled -> (reported ?: ModRuntime(ModRuntimeState.DISABLED))
            .copy(state = ModRuntimeState.DISABLED, why = null, pid = null)
        reported != null -> reported
        bun == null -> ModRuntime(ModRuntimeState.FAILED, BUN_NOT_FOUND)
        else -> ModRuntime(ModRuntimeState.STARTING)
    }
}
