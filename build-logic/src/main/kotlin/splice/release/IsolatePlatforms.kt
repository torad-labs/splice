// The platforms a release carries a native code-mode host for, and which of them a build ships.
package splice.release

/**
 * One list for the two places that must agree: the module that stages the hosts ([shipped]) and the release
 * staging that refuses a jar missing any of them ([every]). Hosts are tens of megabytes each, so a developer's
 * own build ships only the host's; a release ships all four, because an install on any of those hosts starts code
 * mode from the host the jar carries.
 */
object IsolatePlatforms {
    /** Every platform the release publishes a native code-mode host for, with the target its host is built for. */
    val targets: Map<String, String> = mapOf(
        "linux-amd64" to "x86_64-unknown-linux-musl",
        "linux-aarch64" to "aarch64-unknown-linux-musl",
        "darwin-aarch64" to "aarch64-apple-darwin",
        "windows-amd64" to "x86_64-pc-windows-msvc",
    )

    /** Every platform the release publishes a native code-mode host for. */
    val every: List<String> = targets.keys.toList()

    /** The platform of the machine running Gradle: the one host a local run can load. Null on a machine no host is
     *  published for (an Intel Mac). */
    fun host(os: String, arch: String): String? {
        val name = os.lowercase()
        val system = when {
            name.startsWith("windows") -> "windows"
            name.startsWith("mac") -> "darwin"
            name.startsWith("linux") -> "linux"
            else -> null
        }
        val processor = when (arch.lowercase()) {
            "amd64", "x86_64" -> "amd64"
            "aarch64", "arm64" -> "aarch64"
            else -> null
        }
        return "$system-$processor".takeIf { it in every }
    }

    /**
     * The platforms a build ships. [allPlatforms] is the `splice.allPlatforms` property when it was given, and otherwise
     * whether this is a hosted run (`CI` set), which is a release path. A local release or beta gives the property.
     * A developer's build on a machine with no host ships none.
     */
    fun shipped(allPlatforms: Boolean?, hosted: Boolean, os: String, arch: String): List<String> =
        if (allPlatforms ?: hosted) every else listOfNotNull(host(os, arch))
}
