// NEW: the catalog (modes/README.md, "How splice finds a mode"). Every mode's jar names its folder in the mode index
// and carries its ServiceLoader entry (the splice.mode plugin writes both); the catalog reads every folder the index
// names, checks it whole, and checks the modes against each other: a mode that fails either check is not among them. A
// mode's own tests read it the same way from their classpath, and the daemon reads it once at boot from its jar.
package splice.modes.api

import splice.core.util.DaemonLog
import splice.core.util.SafeFailureText
import java.util.ServiceConfigurationError
import java.util.ServiceLoader

// why: the ServiceLoader steps past an entry it cannot load, and this bounds the walk should one ever fail in place.
private const val MAX_LOAD_FAILURES = 1000

/** The modes found whole and sharing no server or tool name, sorted by name, a finding for every fault, all at once
 *  ("mode <name>: ..."), and every mode the jar lists, whole or not, by its folder name. */
public data class ModeCatalog(val modes: List<FoundMode>, val findings: List<String>, val listed: List<String>) {
    /** The whole mode named [name], or null. */
    public fun mode(name: String): FoundMode? = modes.firstOrNull { it.name == name }
}

/** Catalog discovery for the host and mode tests, not part of the external handler contract.
 *  With [requireLocalProviders], every service registration must resolve to a provider defined by [loader]. */
public class ModeCatalogReader(
    private val loader: ClassLoader,
    private val requireLocalProviders: Boolean = false,
) {
    public fun read(): ModeCatalog {
        val serviceFindings = mutableListOf<String>()
        val handlers = handlers(serviceFindings)
        val folders = folders()
        val checked = folders.map { ManifestCheck(ModeFolder(it, loader), handlers).check() }
        val shared = mutableListOf<String>()
        val modes = apart(checked.mapNotNull { it.first }.sortedBy { it.name }, shared)
        return ModeCatalog(modes, serviceFindings + checked.flatMap { it.second } + shared, folders.sorted())
    }

    /** The folder names the index lists, each once, in order. */
    private fun folders(): List<String> = loader.getResources(MODE_INDEX).toList()
        .flatMap { url -> url.openStream().use { it.readBytes().decodeToString() }.lines() }
        .map(String::trim).filter(String::isNotEmpty).distinct()

    /** Built-in handler failures are reported by their manifests. An external archive must also have no broken
     *  registrations of its own, and must not name a provider from the parent classpath. */
    private fun handlers(findings: MutableList<String>): Map<String, Mode> {
        val found = LinkedHashMap<String, Mode>()
        val providers = ServiceLoader.load(Mode::class.java, loader).stream().iterator()
        var more = true
        var failures = 0
        while (more) {
            more = try {
                if (providers.hasNext()) {
                    register(providers.next(), found, findings)
                    true
                } else {
                    false
                }
            } catch (failure: ServiceConfigurationError) {
                // ServiceConfigurationError is a java.lang.Error (rethrown by HandledFailures.record),
                // so log safely here while keeping catalog loading resilient to broken third-party archives.
                DaemonLog.write(
                    "[modes] mode service provider configuration failed: " +
                        "${SafeFailureText.render(failure)}${SafeFailureText.site(failure)}",
                )
                ++failures < MAX_LOAD_FAILURES
            } catch (failure: LinkageError) {
                DaemonLog.write(
                    "[modes] mode service provider linkage failed: " +
                        "${SafeFailureText.render(failure)}${SafeFailureText.site(failure)}",
                )
                ++failures < MAX_LOAD_FAILURES
            }
        }
        if (requireLocalProviders && failures > 0) findings += "could not load a mode service provider from the archive"
        return found
    }

    private fun register(
        provider: ServiceLoader.Provider<Mode>,
        found: MutableMap<String, Mode>,
        findings: MutableList<String>,
    ) {
        val type = provider.type()
        if (requireLocalProviders && type.classLoader !== loader) {
            findings += "service provider is not defined in its mod archive"
        } else {
            found[type.name] = provider.get()
        }
    }

    /** [modes] without each that shares a server or an offered tool name with one before it, with a finding in
     *  [findings] for each name it shares. One left out holds neither name from the modes after it. */
    private fun apart(modes: List<FoundMode>, findings: MutableList<String>): List<FoundMode> {
        val servers = HashMap<String, String>()
        val tools = HashMap<String, String>()
        return modes.filter { mode ->
            val server = mode.manifest.server
            val offered = mode.tools.map { it.offeredAs }
            val shared = listOfNotNull(servers[server]?.let { shares(mode.name, "server", server, it) }) +
                offered.mapNotNull { tool -> tools[tool]?.let { shares(mode.name, "tool", tool, it) } }
            if (shared.isEmpty()) {
                servers[server] = mode.name
                offered.forEach { tools[it] = mode.name }
            }
            findings += shared
            shared.isEmpty()
        }
    }

    private fun shares(mode: String, what: String, value: String, first: String): String =
        "mode $mode: $what $value is also mode $first's $what"
}
