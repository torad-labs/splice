package splice.core.install

/** JVM host identity, independent of each release artifact's spelling. Keep the original names for refusals. */
public data class HostSystem(
    public val osName: String = System.getProperty("os.name").orEmpty(),
    public val arch: String = System.getProperty("os.arch").orEmpty(),
) {
    public enum class Os { LINUX, MAC, WINDOWS, OTHER }
    public enum class Cpu { X86_64, ARM64, OTHER }

    public val os: Os = when {
        osName.startsWith("Linux", ignoreCase = true) -> Os.LINUX
        osName.startsWith("Mac", ignoreCase = true) -> Os.MAC
        osName.startsWith("Windows", ignoreCase = true) -> Os.WINDOWS
        else -> Os.OTHER
    }

    public val cpu: Cpu = when (arch.lowercase()) {
        "amd64", "x86_64" -> Cpu.X86_64
        "aarch64", "arm64" -> Cpu.ARM64
        else -> Cpu.OTHER
    }

    /** The native front and holder are published only for linuxX64. Not a probe of either file or the manager. */
    public val supportsMcpHub: Boolean get() = os == Os.LINUX && cpu == Cpu.X86_64
}
