package splice.storage.process

import java.nio.file.Files
import java.nio.file.Path

private const val RUNTIME_DIR = "XDG_RUNTIME_DIR"
private const val BUS_ADDRESS = "DBUS_SESSION_BUS_ADDRESS"

/** Supply pam_systemd's runtime directory to a manager client launched outside a login session.
 * An explicit runtime directory or session bus (including a guest's) always wins. No manager probe here. */
public class UserManagerBus {
    public fun supply(
        builder: ProcessBuilder,
        runtimeRoot: Path = Path.of("/run/user"),
        uid: Int? = processUid(builder.environment()),
    ): ProcessBuilder {
        val env = builder.environment()
        if (uid == null || hasBus(env)) return builder
        val dir = runtimeRoot.resolve(uid.toString())
        if (Files.isDirectory(dir)) env[RUNTIME_DIR] = dir.toString()
        return builder
    }

    private fun hasBus(env: Map<String, String>): Boolean =
        !env[RUNTIME_DIR].isNullOrEmpty() || !env[BUS_ADDRESS].isNullOrEmpty()

    /** Only Linux needs this. A failed uid read belongs to the caller's process-start failure handling. */
    private fun processUid(env: Map<String, String>): Int? {
        val self = Path.of("/proc/self")
        if (hasBus(env) || !Files.exists(self)) return null
        return Files.getAttribute(self, "unix:uid") as? Int
    }
}
