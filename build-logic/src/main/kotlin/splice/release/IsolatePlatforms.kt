// The platforms a release carries a native code-mode host for, and which of them a build ships.
package splice.release

/**
 * One list for the two places that must agree: the module that stages the hosts ([shipped]) and the release
 * staging that refuses a jar missing any of them ([every]). Hosts are tens of megabytes each, so a developer's
 * own build ships only the host's; a release ships all four, because an install on any of those hosts starts code
 * mode from the host the jar carries.
 */
object IsolatePlatforms {
    /** Every platform the release publishes a native code-mode host for. */
    val every: List<String> = listOf("linux-amd64", "linux-aarch64", "darwin-aarch64", "windows-amd64")

    /** The platform of the machine running Gradle: the one host a local run can load. */
    fun host(os: String, arch: String): String {
        val system = os.lowercase()
        val processor = arch.lowercase()
        return when {
            system.startsWith("windows") -> "windows-amd64"
            system.startsWith("mac") -> "darwin-aarch64"
            processor == "aarch64" || processor == "arm64" -> "linux-aarch64"
            else -> "linux-amd64"
        }
    }

    /**
     * The platforms a build ships. [allPlatforms] is the `splice.allPlatforms` property when it was given, and otherwise
     * whether this is a hosted run (`CI` set), which is a release path. A local release or beta gives the property.
     */
    fun shipped(allPlatforms: Boolean?, hosted: Boolean, os: String, arch: String): List<String> =
        if (allPlatforms ?: hosted) every else listOf(host(os, arch))
}
