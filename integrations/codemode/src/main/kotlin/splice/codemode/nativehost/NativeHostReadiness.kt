package splice.codemode.nativehost

import splice.upstream.codemode.availability.CodeModeAvailability
import java.io.IOException
import java.net.URL
import java.util.Locale
import java.util.Properties

// why: pinned manifests are tiny; 4 KiB bounds preflight resource reads before any host payload is opened.
private const val MANIFEST_BYTES: Int = 4096

// Where a build keeps each platform's host, and the list of every platform its tree pins one for (NativeCodeModeHost).
private const val NATIVE_ROOT: String = "splice/codemode/native/"

/** Bounded resource preflight. Payload verification and process startup remain owned by resolve/open. */
internal class NativeHostReadiness(
    resources: ClassLoader? = Thread.currentThread().contextClassLoader,
    private val os: String = System.getProperty("os.name"),
    private val arch: String = System.getProperty("os.arch"),
) {
    private val loader = resources ?: ClassLoader.getSystemClassLoader()
    private val pinned: NativeHostBundle by lazy { read() }

    fun availability(): CodeModeAvailability = try {
        bundle()
        CodeModeAvailability.Available
    } catch (error: IOException) {
        CodeModeAvailability.Unavailable(checkNotNull(error.message))
    }

    fun bundle(): NativeHostBundle = pinned

    /** Whether the tree this artifact was built from pins a host for this machine: a build made for it holds one. False
     *  on a machine no host targets (an Intel Mac), where no other build helps. */
    fun pinnedForThisMachine(): Boolean {
        val machine = architecture()?.let { processor -> system()?.let { "$it-$processor" } } ?: return false
        val index = loader.getResourceAsStream(NATIVE_ROOT + "platforms")?.use { it.readNBytes(MANIFEST_BYTES) }
            ?: return false
        return index.decodeToString().lineSequence().any { it.trim() == machine }
    }

    private fun read(): NativeHostBundle {
        val platform = platform()
        val root = "$NATIVE_ROOT$platform/"
        val properties = manifest(root, platform)
        verify(properties)
        val sha256 = properties.getProperty("sha256")
        if (sha256 == null || !sha256.matches(Regex("[a-f0-9]{64}"))) {
            throw IOException("Bundled native host has no valid SHA-256 identity")
        }
        val payload = loader.getResource(root + "codex-code-mode-host.gz")
            ?: throw IOException("Bundled native host payload is missing")
        return NativeHostBundle(platform, sha256, payload)
    }

    private fun manifest(root: String, platform: String): Properties {
        val resource = loader.getResourceAsStream(root + "host.properties")
            ?: throw IOException("This splice artifact has no pinned native code-mode host for $platform")
        val bytes = try {
            resource.use { it.readNBytes(MANIFEST_BYTES + 1) }
        } catch (error: IOException) {
            // The JVM's own message may be missing.
            throw IOException("Bundled native host manifest could not be read", error)
        }
        return properties(bytes)
    }

    private fun properties(bytes: ByteArray): Properties {
        if (bytes.size > MANIFEST_BYTES) throw IOException("Bundled native host manifest is too large")
        return try {
            Properties().apply { bytes.inputStream().use(::load) }
        } catch (error: IllegalArgumentException) {
            throw IOException("Bundled native host manifest is malformed", error)
        }
    }

    private fun verify(properties: Properties) {
        val expected = mapOf(
            "protocolVersion" to "1",
            "release" to NATIVE_HOST_RELEASE,
            "sourceRevision" to NATIVE_HOST_SOURCE_REVISION,
        )
        if (expected.any { (name, value) -> properties.getProperty(name) != value }) {
            throw IOException("Bundled native host does not match the pinned Codex release and source")
        }
    }

    private fun platform(): String {
        val architecture = architecture() ?: throw IOException("Unsupported native code-mode architecture: $arch")
        val system = system() ?: throw IOException("Unsupported native code-mode system: $os")
        return "$system-$architecture"
    }

    private fun architecture(): String? = when (arch.lowercase(Locale.ROOT)) {
        "amd64", "x86_64" -> "amd64"
        "aarch64", "arm64" -> "aarch64"
        else -> null
    }

    private fun system(): String? {
        val system = os.lowercase(Locale.ROOT)
        return when {
            system.startsWith("windows") -> "windows"
            system.startsWith("mac") -> "darwin"
            system.startsWith("linux") -> "linux"
            else -> null
        }
    }
}

internal data class NativeHostBundle(val platform: String, val sha256: String, val payload: URL)
