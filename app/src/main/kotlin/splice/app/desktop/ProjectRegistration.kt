package splice.app.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.client.mcp.ClaudeCodeVersionsDir
import splice.client.wrap.UNWRAPPED_CLAUDE
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.util.JsonScalars
import splice.core.util.PathProbe
import splice.sessions.peer.codex.NativeProcess
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermissions

// why: same registration ceiling as SessionRegistry; an oversized file is not evidence.
private const val REGISTRATION_BYTES = 65_536

// why: bound the operator's multi-project settings read, including large plugin lists.
private const val TRUST_BYTES = 16_777_216

// why: Desktop writes a small installation receipt, never the executable or its archive.
private const val DESKTOP_RECEIPT_BYTES = 65_536
private val privatePermissions = PosixFilePermissions.fromString("rwx------")

/** Folder trust is an explicit grant for the canonical working directory in the operator's own config.
 *  Neither a transcript nor a Desktop history record nor a launch's claimed cwd is a live registration. */
internal class ProjectRegistration(private val home: Path) {
    private val user = Files.getOwner(Path.of("/proc/self"))

    fun trusted(id: String, root: Path): NativeProcess? {
        val config = home.resolve(UserHome.CLAUDE_DIR)
        val sessions = config.resolve("sessions")
        // Claude commonly creates .claude and registration files under umask 002. Authority
        // comes from the private sessions directory and the separate, protected .claude.json.
        if (!safe(home) || !owned(config)) return null
        if (!safe(sessions) || !granted(root)) return null
        return Files.newDirectoryStream(sessions, "*.json").use { files ->
            files.asSequence().mapNotNull { file -> registration(file, id, root) }.singleOrNull()
        }
    }

    private fun granted(root: Path): Boolean {
        val settings = read(home.resolve(".claude.json"), TRUST_BYTES)
        val projects = settings?.get("projects") as? JsonObject
        val entry = projects?.get(root.toString()) as? JsonObject
        return entry?.get("hasTrustDialogAccepted") == JsonPrimitive(true)
    }

    private fun registration(file: Path, id: String, root: Path): NativeProcess? {
        val pid = file.fileName.toString().removeSuffix(".json").toLongOrNull() ?: return null
        val row = read(file, REGISTRATION_BYTES, registration = true) ?: return null
        return when {
            JsonScalars.strIfString(row["sessionId"]) != id -> null
            file.fileName.toString() != "$pid.json" -> null
            !matches(JsonScalars.strIfString(row["cwd"]), root) -> null
            else -> process(pid, row)
        }
    }

    private fun process(pid: Long, row: JsonObject): NativeProcess? {
        if (pid <= 0 || row["pid"] != JsonPrimitive(pid)) return null
        if (Files.getOwner(Path.of("/proc/$pid")) != user || !installedClient(pid)) return null
        return NativeProcess(
            pid,
            JsonScalars.strOrEmpty(row["procStart"]),
            JsonScalars.strIfString(row["pidDomain"]),
        )
    }

    private fun installedClient(pid: Long): Boolean {
        val running = Path.of("/proc/$pid/exe")
        val executable = running.toRealPath()
        if (!Files.isRegularFile(executable, NOFOLLOW_LINKS) || !safe(executable)) return false
        if (!Files.isExecutable(executable) || !Files.isSameFile(running, executable)) return false
        val installed = if (executable.parent == ClaudeCodeVersionsDir(home).path()) {
            selected(home.resolve(".local/bin/claude"), executable) ||
                selected(StatePaths(homeDir = home).stateDir.resolve(UNWRAPPED_CLAUDE), executable)
        } else {
            desktopRuntime(executable) && receipt(executable, running)
        }
        return installed && Files.isSameFile(running, executable)
    }

    /** A version lying in the installation tree is not enough: a launcher owned by this user must select it. */
    private fun selected(link: Path, executable: Path): Boolean {
        if (!Files.isSymbolicLink(link) || Files.getOwner(link, NOFOLLOW_LINKS) != user) return false
        return PathProbe.resolved(link) == executable && Files.isSameFile(link, executable)
    }

    private fun receipt(executable: Path, running: Path): Boolean {
        val file = executable.resolveSibling(".payload")
        val payload = read(file, DESKTOP_RECEIPT_BYTES) ?: return false
        if (!privatePermissions.containsAll(Files.getPosixFilePermissions(file, NOFOLLOW_LINKS))) return false
        return DesktopPayloadDigest.matches(running, payload)
    }

    private fun desktopRuntime(executable: Path): Boolean {
        val config = home.resolve(".config")
        val base = executable.parent?.parent?.parent ?: return false
        return executable.fileName.toString() == "claude" && base in listOf(
            config.resolve("Claude-3p/claude-code"),
            config.resolve("claude-splice/Claude-3p/claude-code"),
        )
    }

    private fun matches(cwd: String, root: Path): Boolean {
        val path = Path.of(cwd)
        return path.isAbsolute && path.toRealPath() == root
    }

    private fun owned(path: Path): Boolean =
        !Files.isSymbolicLink(path) && Files.getOwner(path, NOFOLLOW_LINKS) == user

    private fun safe(path: Path): Boolean {
        if (!owned(path)) return false
        return Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).none { it == GROUP_WRITE || it == OTHERS_WRITE }
    }

    private fun read(file: Path, limit: Int, registration: Boolean = false): JsonObject? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val allowed = if (registration) owned(file) else safe(file)
        if (!allowed) return null
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        return bytes.takeIf { it.size <= limit }?.let {
            JsonScalars.strictObjectOrNull(Json, it.decodeToString(throwOnInvalidSequence = true))
        }
    }
}
