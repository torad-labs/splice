// NEW: ChatGPT (Splice). The folder `splice launch chatgpt-desktop` gives the ChatGPT app, beside the person's own
// and apart from it: `chatgpt-splice` where this system keeps application data, holding
//
//   codex-home/   the app's Codex home (`CODEX_HOME`): `config.toml`, which names the gateway, and everything the app
//                 keeps there itself (threads, plugins, its model cache, whether it is signed in)
//   electron/     the app's own profile (`CODEX_ELECTRON_USER_DATA_PATH` and `--user-data-dir`): windows, caches and
//                 the lock that says an app is open on it
//
// The person's own app keeps `~/.codex` and its own profile, and nothing here reads or writes either.
package splice.desktop.chatgpt

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

public class ChatGptProfile(public val root: Path) {
    public val home: Path = root.resolve("codex-home")
    public val electron: Path = root.resolve("electron")
    public val config: Path = home.resolve("config.toml")

    /** Whether the app has been opened on this profile before. */
    public fun opened(): Boolean = Files.exists(electron.resolve("Local State"), LinkOption.NOFOLLOW_LINKS)

    /** Both folders there, and `config.toml` naming the gateway at [baseUrl] with the key [credential] prints. */
    public fun onGateway(baseUrl: String, credential: Path) {
        Files.createDirectories(home)
        Files.createDirectories(electron)
        val existing = if (Files.isRegularFile(config)) Files.readString(config) else ""
        val wanted = ChatGptConfigToml().onGateway(existing, baseUrl, credential)
        if (wanted != existing) SecureFile.writeAtomic0600(config, wanted)
    }

    /** The process an app open on this profile runs as; null where none is open on it. Chromium keeps the lock as a
     *  link named `<host>-<pid>`, and leaves it behind when it dies, so a lock whose process is gone counts as none. */
    public fun holder(): Long? {
        val lock = electron.resolve("SingletonLock")
        if (!Files.isSymbolicLink(lock)) return null
        // A lock taken away between the two reads is no lock; the failure is recorded.
        val named = Cancellables.runCatchingBestEffort { Files.readSymbolicLink(lock).toString() }
            .onFailure { HandledFailures.record("chatgpt.profile.lock", it) }
            .getOrNull()
        val pid = named?.substringAfterLast('-')?.toLongOrNull() ?: return null
        return pid.takeIf { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) }
    }
}

/** The profile folder's name where the system keeps application data. */
public const val CHATGPT_SPLICE_DIR_NAME: String = "chatgpt-splice"

/** What the launcher is called wherever a person reads its name. */
public const val CHATGPT_SPLICE_APP_NAME: String = "ChatGPT (Splice)"
