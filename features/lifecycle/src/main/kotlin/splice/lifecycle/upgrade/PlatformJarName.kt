// NEW: Nov 12, 2026: a release lists one jar per platform beside splice.jar, the jar that holds all four platforms'
// native code-mode hosts. This is the name a platform's own jar is published under, as install.sh spells it
// (platform_jar there) and as the build cuts it (PlatformJar in build-logic).
package splice.lifecycle.upgrade

import splice.core.install.HostSystem

/** The name a release gives the jar of the machine this process runs on, from the JVM's own words for its system and
 *  processor. Null for a system or a processor no jar is cut for. A name the release does not list is not taken: the
 *  caller reads the release's sums, so an Intel Mac, which has a name here and no jar there, takes the jar of all four. */
internal class PlatformJarName(val host: HostSystem = HostSystem()) {
    fun jar(): String? {
        val system = when (host.os) {
            HostSystem.Os.LINUX -> "linux"
            HostSystem.Os.MAC -> "darwin"
            HostSystem.Os.WINDOWS -> "windows"
            HostSystem.Os.OTHER -> return null
        }
        val processor = when (host.cpu) {
            HostSystem.Cpu.X86_64 -> "amd64"
            HostSystem.Cpu.ARM64 -> "aarch64"
            HostSystem.Cpu.OTHER -> return null
        }
        return "splice-$system-$processor.jar"
    }
}
