package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.install.HostSystem
import splice.lifecycle.seatd.SeatdPlatform

class ReleasePlatformsTest {
    @Test
    fun `the platform jar and seatd pin retain their own asset names for the same machine`() {
        fun assets(os: String, arch: String, jar: String?, seatd: String?) {
            val host = HostSystem(os, arch)
            assertEquals(jar, PlatformJarName(host).jar(), "$os $arch")
            assertEquals(seatd, SeatdPlatform(host).key(), "$os $arch")
        }
        for (arch in listOf("x86_64", "AMD64")) {
            assets("Linux", arch, "splice-linux-amd64.jar", "linux-x86_64")
            assets("Mac OS X", arch, "splice-darwin-amd64.jar", "darwin-x86_64")
        }
        for (arch in listOf("aarch64", "arm64")) {
            assets("Linux", arch, "splice-linux-aarch64.jar", "linux-aarch64")
            assets("Mac OS X", arch, "splice-darwin-aarch64.jar", "darwin-arm64")
        }
        assets("Windows 11", "amd64", "splice-windows-amd64.jar", null)
        assets("Windows 11", "ARM64", "splice-windows-aarch64.jar", null)
        assets("Linux", "riscv64", null, null)
        assets("FreeBSD", "amd64", null, null)
    }
}
