// NEW: ChatGPT (Splice). The ChatGPT desktop app as this machine has it, found before `splice launch
// chatgpt-desktop` opens it, with the versions its own files state, so the launch can say what it found.
//
// The app is the one that runs Codex: bundle id `com.openai.codex` on macOS, in Applications as `ChatGPT.app` (or
// `Codex.app`, its name before), and the `chatgpt` program on Linux, where it is a preview. An app of the same name
// with another bundle id is OpenAI's chat-only app, which has no Codex and no provider to set. The Codex it carries
// states its version in `codex-cli/codex-package.json` among the app's resources; that is the version that decides
// the configuration it reads and the requests it sends.
package splice.desktop.chatgpt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.config.UserHome
import splice.core.install.HostSystem
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.desktop.setup.MAC_APPS_DIR_ENV
import splice.desktop.setup.MAC_APPS_DIR_PROPERTY
import java.nio.file.Files
import java.nio.file.Path

/** The ChatGPT app on this machine: [program] is what starts it (the `.app` bundle on macOS, the executable on
 *  Linux), [version] the app's own version and [codex] the version of the Codex it carries, each null where the
 *  app's files do not say. */
public class ChatGptInstall(public val program: Path, public val version: String?, public val codex: String?) {
    /** Whether the Codex it carries is one splice was checked with. */
    public val checked: Boolean get() = codex?.startsWith("$CHECKED_CODEX.") == true

    /** The versions as a person reads them: `ChatGPT 26.1218.102019 (Codex 0.180.0)`. */
    public fun named(): String {
        val app = listOfNotNull("ChatGPT", version).joinToString(" ")
        return if (codex == null) app else "$app (Codex $codex)"
    }
}

public sealed class ChatGptFound {
    public class Installed(public val app: ChatGptInstall) : ChatGptFound()

    /** An app of the name at [path] that is not the one that runs Codex: its bundle id is [bundleId]. */
    public class Other(public val path: Path, public val bundleId: String) : ChatGptFound()

    /** No app in any of [looked]. */
    public class Absent(public val looked: List<Path>) : ChatGptFound()
}

public class ChatGptApps(
    private val env: EnvReader,
    osName: String = System.getProperty("os.name").orEmpty(),
    /** The folder system paths are read under, in place of `/`. */
    private val systemRoot: Path = Path.of("/"),
) {
    public val mac: Boolean = HostSystem(osName).os == HostSystem.Os.MAC || osName.startsWith("Darwin", true)

    public fun find(): ChatGptFound = if (mac) bundle() else program()

    private fun bundle(): ChatGptFound {
        val applications = System.getProperty(MAC_APPS_DIR_PROPERTY)?.takeIf(String::isNotBlank)?.let(Path::of)
            ?: env(MAC_APPS_DIR_ENV)?.takeIf(String::isNotBlank)?.let(Path::of)
            ?: systemRoot.resolve("Applications")
        val looked = listOf(applications, UserHome.dir(env).resolve("Applications"))
            .flatMap { folder -> MAC_BUNDLES.map(folder::resolve) }
        val present = looked.filter(Files::isDirectory).map { it to plist(it) }
        // A bundle whose list can't be read is taken for the app: only a list that names another app says otherwise.
        val codex = present.firstOrNull { (_, plist) -> string(plist, BUNDLE_ID) in setOf(null, CODEX_BUNDLE_ID) }
        if (codex != null) {
            val (path, plist) = codex
            val carried = version(path.resolve("Contents/Resources"))
            return ChatGptFound.Installed(ChatGptInstall(path, string(plist, BUNDLE_VERSION), carried))
        }
        val (path, plist) = present.firstOrNull() ?: return ChatGptFound.Absent(looked)
        return ChatGptFound.Other(path, string(plist, BUNDLE_ID).orEmpty())
    }

    private fun program(): ChatGptFound {
        val onPath = env("PATH").orEmpty().split(':').filter(String::isNotBlank).map { Path.of(it, LINUX_PROGRAM) }
        val looked = onPath + LINUX_FOLDERS.map { systemRoot.resolve(it).resolve(LINUX_PROGRAM) }
        val found = looked.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?: return ChatGptFound.Absent(looked)
        // Electron keeps an app's resources beside its program, which a link on the PATH points at.
        val beside = Cancellables.runCatchingBestEffort { found.toRealPath().parent }
            .onFailure { HandledFailures.record("chatgpt.app.real_path", it) }
            .getOrNull()
        return ChatGptFound.Installed(ChatGptInstall(found, null, beside?.let { version(it.resolve("resources")) }))
    }

    /** The files on this machine by which an administrator decides Codex's settings, this app's included: they win
     *  over the `config.toml` splice writes, and can name the provider. */
    public fun managed(): List<Path> {
        val preferences = systemRoot.resolve("Library/Managed Preferences")
        val files = MANAGED_FILES.map(systemRoot::resolve) +
            listOf(preferences, preferences.resolve(System.getProperty("user.name").orEmpty()))
                .map { it.resolve(MANAGED_PLIST) }
        return files.distinct().filter(Files::isRegularFile)
    }

    /** The version of the Codex under [resources], as its package file states it. */
    private fun version(resources: Path): String? {
        val text = read(resources.resolve("codex-cli/codex-package.json")) ?: return null
        val stated = Cancellables.runCatchingBestEffort { Json.parseToJsonElement(text) as? JsonObject }
            .onFailure { HandledFailures.record("chatgpt.app.codex_package", it) }
            .getOrNull()
        return stated?.let { JsonScalars.str(it, "version") }?.takeIf(String::isNotBlank)
    }

    private fun plist(bundle: Path): String = read(bundle.resolve("Contents/Info.plist")).orEmpty()

    /** The string [key] holds in [plist], an XML property list; null where it holds none, or the list is binary. */
    private fun string(plist: String, key: String): String? =
        Regex("<key>${Regex.escape(key)}</key>\\s*<string>([^<]*)</string>").find(plist)?.groupValues?.get(1)
            ?.trim()?.takeIf(String::isNotEmpty)

    /** The text of [file]; null where there is none, or it can't be read, which is recorded. */
    private fun read(file: Path): String? {
        if (!Files.isRegularFile(file)) return null
        return Cancellables.runCatchingBestEffort { Files.readString(file) }
            .onFailure { HandledFailures.record("chatgpt.app.read", it) }
            .getOrNull()
    }
}

/** The Codex the ChatGPT app carried when splice was checked with it, as `major.minor`. */
public const val CHECKED_CODEX: String = "0.180"

private const val CODEX_BUNDLE_ID = "com.openai.codex"
private const val BUNDLE_ID = "CFBundleIdentifier"
private const val BUNDLE_VERSION = "CFBundleShortVersionString"
private val MAC_BUNDLES = listOf("ChatGPT.app", "Codex.app")

// What the Linux packages name the app's program, and where a package puts it when it is not on the PATH.
private const val LINUX_PROGRAM = "chatgpt"
private val LINUX_FOLDERS = listOf("usr/bin", "usr/local/bin")

// Where an administrator's Codex settings are: the system files on macOS and Linux, and macOS's managed preferences.
private val MANAGED_FILES = listOf("etc/codex/managed_config.toml", "etc/codex/requirements.toml")
private const val MANAGED_PLIST = "com.openai.codex.plist"
