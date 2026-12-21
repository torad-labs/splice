package splice.mods.run

import splice.core.util.EnvReader
import splice.mods.install.InstalledMod
import splice.mods.install.ModBunRuntime
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import java.io.File
import java.nio.file.Path

/** Build rather than edit the inherited environment. Bun must not repopulate it from a dotenv file. */
internal class ModChildEnv(private val env: EnvReader) {
    public fun command(mod: InstalledMod, runtime: ModBunRuntime, host: Path, data: Path): ProcessBuilder =
        ProcessRunner().prepare(
            SpawnRequest(
                listOf(
                    runtime.executable.toString(),
                    "--config=/dev/null",
                    "--no-env-file",
                    "--no-install",
                    host.toString(),
                ),
                context = ProcessContext(mod.root, values(mod, runtime, data), inherit = false),
                output = ProcessBuilder.Redirect.PIPE,
                error = ProcessBuilder.Redirect.PIPE,
            ),
        )

    private fun values(mod: InstalledMod, runtime: ModBunRuntime, data: Path): Map<String, String> = buildMap {
        for (key in listOf("HOME", "LANG", "TMPDIR")) env(key)?.let { put(key, it) }
        val path = listOfNotNull(runtime.executable.parent?.toString(), env("PATH")?.takeIf(String::isNotBlank))
        put("PATH", path.joinToString(File.pathSeparator))
        put("SPLICE_MOD_NAME", mod.server)
        mod.project?.let { put("SPLICE_PROJECT_ROOT", it.root.toString()) }
        put("SPLICE_MOD_ROOT", mod.root.toString())
        put("SPLICE_MOD_DATA", data.toString())
        putAll(runtime.env)
    }
}
