package splice.app.mods.run

import splice.app.mods.install.ModPrivateDir
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Path

internal class ModHostScript(modsDir: Path) {
    private val file = modsDir.resolve("host/host.ts")
    private val prepared = mutableSetOf<Path>()
    private var ready = false

    /**
     * One extraction per daemon with a runnable mod, before any mod code executes. It also writes an empty
     * `tsconfig.json` above every installed copy: Bun reads the nearest one, and without it a file in some parent
     * of the state directory could alias a mod's imports to code Splice never hashed.
     */
    @Synchronized
    fun install(folder: Boolean): Path {
        if (!ready) {
            ModPrivateDir.create(file.parent)
            extract(file)
            extract(file.resolveSibling("guardian.ts"))
            ready = true
        }
        val copies = file.parent.parent.resolve(if (folder) "generations" else "installed")
        if (copies !in prepared) {
            ModPrivateDir.create(copies)
            SecureFile.writeAtomic0600(copies.resolve("tsconfig.json"), "{}\n")
            prepared.add(copies)
        }
        return file
    }

    private fun extract(target: Path) {
        val resource = javaClass.classLoader.getResourceAsStream("splice/mods/${target.fileName}")
            ?: throw IOException("the packaged mod file ${target.fileName} is missing")
        SecureFile.writeAtomic0600(target, resource.use { it.readBytes() })
    }
}
