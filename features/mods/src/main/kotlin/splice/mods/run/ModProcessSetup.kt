package splice.mods.run

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.mods.install.InstalledMod
import splice.mods.install.ModBun
import splice.mods.install.ModBunRuntime
import splice.mods.install.ModPrivateDir
import splice.storage.config.StatePaths
import java.io.IOException

/** Only the first launch of a hot replacement may overlap its predecessor. */
internal data class ModBoot(val mod: InstalledMod, val replacing: ModIdentity?)

internal class ModProcessSetup(
    private val paths: StatePaths,
    log: LogSink,
    private val calls: ModCalls,
    val bun: ModBun,
    val catalog: ModSurfaceCatalog,
    private val io: CoroutineDispatcher,
) {
    private val script = ModHostScript(paths.modsDir)
    private val env = ModChildEnv(paths.envReader)
    val records = ModRunRecords(paths.modsDir, log)

    fun launch(
        boot: ModBoot,
        runtime: ModBunRuntime,
        output: ModOutput,
        pipe: ModPipe,
        stop: Deferred<String>,
    ): ModProcess? {
        if (stop.isCompleted) return null
        val mod = boot.mod
        if (!records.supported) throw IOException("mods run on Linux and macOS only")
        val data = paths.modsDir.toAbsolutePath().normalize().resolve("data").resolve(mod.name)
        catalog.beforeFirstRun()
        ModPrivateDir.create(data)
        val host = script.install(mod.generation != null).toAbsolutePath().normalize()
        val command = ModProcessGroup.isolate(
            env.command(mod, runtime, host, data),
            host.resolveSibling("guardian.ts"),
        )
        val turn: ModStartTurn = records.turn(mod.name)
        return turn.use {
            val slot = records.available(mod.name, boot.replacing)
            if (stop.isCompleted) null else spawn(mod, command, output, pipe, slot)
        }
    }

    private fun spawn(
        mod: InstalledMod,
        command: ProcessBuilder,
        output: ModOutput,
        pipe: ModPipe,
        slot: String,
    ): ModProcess {
        val child = command.start()
        val admission = Cancellables.runCatchingBestEffort {
            val identity = ModProcessIdentity.of(child.toHandle()) ?: error("could not identify the mod guardian")
            records.begin(mod.name, slot, identity).also { ModProcessGroup.admit(child) }
        }.onFailure { failure ->
            // EOF before the admission byte releases the guardian without running mod code.
            try {
                child.outputStream.close()
            } catch (closeFailure: IOException) {
                failure.addSuppressed(closeFailure)
            }
        }.getOrThrow()
        return ModProcess(child, mod.name, calls, output, pipe, io, admission)
    }
}

internal class ModOutput(paths: StatePaths, name: String, daemonLog: LogSink, val clock: WallClock) {
    val drops = ModDrops()
    val log = ModLog(paths.logsDir.resolve("mods").resolve("$name.log"), drops, clock, daemonLog)
}
