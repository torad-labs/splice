package splice.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.client.ClaudeFolderGrant
import splice.client.mcp.ClaudeCodeVersionsDir
import splice.client.wrap.UNWRAPPED_CLAUDE
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.mods.ProjectTrust
import splice.sessions.peer.codex.NativeProcess
import splice.storage.config.StatePaths
import splice.storage.io.KeptReading
import splice.storage.io.PathProbe
import splice.storage.process.LinuxProc
import splice.storage.process.SessionRegistrationFiles
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalLookupService

// why: same registration ceiling as SessionRegistry; an oversized file is not evidence.
private const val REGISTRATION_BYTES = 65_536

// why: bound the operator's multi-project settings read, including large plugin lists.
private const val TRUST_BYTES = 16_777_216

// why: Desktop writes a small installation receipt, never the executable or its archive.
private const val DESKTOP_RECEIPT_BYTES = 65_536
private val proc = LinuxProc()
private val privatePermissions = PosixFilePermissions.fromString("rwx------")

/** Folder trust is Claude Code's own grant for the session's canonical working directory, read from the operator's
 *  config the way Claude Code reads it ([ClaudeFolderGrant]). Neither a transcript nor a Desktop history record nor a
 *  launch's claimed cwd is a live registration: the session's folder comes from the registration Claude Code itself
 *  keeps for its live process. On macOS, which has no /proc, the process facts come from the JDK's process handle. */
public class ProjectRegistration(home: Path) : ProjectTrust {
    // The real home: macOS reports a process's executable by its real path, so /tmp homes compare as /private/tmp.
    private val home = PathProbe.real(home)
    private val linux = Files.isDirectory(proc.self)
    private val user = if (linux) {
        Files.getOwner(proc.self)
    } else {
        home.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
    }
    private val grant = ClaudeFolderGrant()
    private val settings = this.home.resolve(".claude.json")
    private val grants = KeptReading(settings) { file -> parsed(file, TRUST_BYTES)?.let(grant::accepted).orEmpty() }

    /** The live client processes registered for session [id] in [root], when the operator trusts [root]. A session
     *  picked up again while its last process is still ending has two. */
    public fun trusted(id: String, root: Path): List<NativeProcess> =
        live(id).filter { it.second == root }.map { it.first }

    /** The trusted folder of live session [id], or null when its live registrations name no single one or no grant. */
    override fun folder(id: String): Path? = live(id).map { it.second }.distinct().singleOrNull()

    /** Whether the operator's own config trusts [root], a real path. */
    override fun granted(root: Path): Boolean = safe(home) && grant.trusted(accepted(), root)

    private fun live(id: String): List<Pair<NativeProcess, Path>> {
        val config = home.resolve(UserHome.CLAUDE_DIR)
        val sessions = config.resolve("sessions")
        // Claude commonly creates .claude and registration files under umask 002. Authority
        // comes from the private sessions directory and the separate, protected .claude.json.
        if (!safe(home) || !owned(config)) return emptyList()
        if (!safe(sessions)) return emptyList()
        val accepted = accepted()
        if (accepted.isEmpty()) return emptyList()
        val found = Files.newDirectoryStream(sessions, SessionRegistrationFiles).use { files ->
            files.asSequence().mapNotNull { file -> readable(file, id) }.toList()
        }
        return found.filter { grant.trusted(accepted, it.second) }
    }

    /** One registration that cannot be read says nothing of the session's others. */
    private fun readable(file: Path, id: String): Pair<NativeProcess, Path>? =
        Cancellables.runCatchingBestEffort { registration(file, id) }
            .onFailure { HandledFailures.record("door.project.registration", it) }
            .getOrNull()

    private fun registration(file: Path, id: String): Pair<NativeProcess, Path>? {
        val pid = SessionRegistrationFiles.pid(file) ?: return null
        val row = read(file, REGISTRATION_BYTES, registration = true) ?: return null
        val cwd = PathProbe.spelled(JsonScalars.strIfString(row["cwd"]))?.takeIf { it.isAbsolute }
        return cwd?.takeIf { JsonScalars.strIfString(row["sessionId"]) == id }
            ?.let { folder -> process(pid, row)?.let { it to folder.toRealPath() } }
    }

    private fun process(pid: Long, row: JsonObject): NativeProcess? {
        if (pid <= 0 || row["pid"] != JsonPrimitive(pid)) return null
        // A client that crashed, or that a reboot ended, leaves its registration beside the resumed session's own.
        if (linux && !Files.exists(proc.process(pid))) return null
        val live = LiveProcess(pid, linux, home.fileSystem.userPrincipalLookupService)
        if (live.owner != user || live.running?.let(::installedClient) != true) return null
        return NativeProcess(
            pid,
            JsonScalars.strOrEmpty(row["procStart"]),
            JsonScalars.strIfString(row["pidDomain"]),
        )
    }

    private fun installedClient(running: Path): Boolean {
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
        val config = if (linux) home.resolve(".config") else home.resolve("Library/Application Support")
        val base = executable.parent?.parent?.parent ?: return false
        return executable.fileName.toString() == "claude" && base in listOf(
            config.resolve("Claude-3p/claude-code"),
            config.resolve("claude-splice/Claude-3p/claude-code"),
        )
    }

    private fun owned(path: Path): Boolean =
        !Files.isSymbolicLink(path) && Files.getOwner(path, NOFOLLOW_LINKS) == user

    private fun safe(path: Path): Boolean {
        if (!owned(path)) return false
        return Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).none { it == GROUP_WRITE || it == OTHERS_WRITE }
    }

    /** The folders the operator's config trusts. Every call checks that only the operator can write the file; what it
     *  says is read again once it changes. */
    private fun accepted(): Set<String> =
        if (Files.isRegularFile(settings, NOFOLLOW_LINKS) && safe(settings)) grants.current() else emptySet()

    private fun read(file: Path, limit: Int, registration: Boolean = false): JsonObject? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val allowed = if (registration) owned(file) else safe(file)
        return if (allowed) parsed(file, limit) else null
    }

    private fun parsed(file: Path, limit: Int): JsonObject? {
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        return bytes.takeIf { it.size <= limit }?.let {
            JsonScalars.strictObjectOrNull(Json, it.decodeToString(throwOnInvalidSequence = true))
        }
    }
}

/** One live process's owner and running executable: from /proc on Linux, from the JDK's process handle on macOS. */
private class LiveProcess(pid: Long, linux: Boolean, lookup: UserPrincipalLookupService) {
    private val handle = if (linux) null else ProcessHandle.of(pid).orElse(null)?.info()
    val owner: UserPrincipal? = if (linux) {
        Files.getOwner(proc.process(pid))
    } else {
        handle?.user()?.orElse(null)?.let(lookup::lookupPrincipalByName)
    }
    val running: Path? by lazy {
        if (linux) proc.executable(pid) else handle?.command()?.orElse(null)?.let(Path::of)
    }
}
