package splice.app.mods.run

import splice.app.mods.install.InstalledMod
import splice.app.mods.install.ModBunRuntime
import splice.core.util.EnvReader
import java.io.File
import java.nio.file.Path

/** Build rather than edit the inherited environment. Bun must not repopulate it from a dotenv file. */
internal class ModChildEnv(private val env: EnvReader) {
    fun command(mod: InstalledMod, runtime: ModBunRuntime, host: Path, data: Path): ProcessBuilder =
        ProcessBuilder(
            runtime.executable.toString(),
            "--config=/dev/null",
            "--no-env-file",
            "--no-install",
            host.toString(),
        )
            .directory(mod.root.toFile())
            .apply {
                environment().clear()
                environment().putAll(values(mod, runtime, data))
            }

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
