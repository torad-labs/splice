// What a build says of code mode's host on a machine, over this build's own resources: the answer a turn gets, and
// whether a build made for that machine would hold the host. The second is what lets `splice doctor` and the installer
// name a fix (install this machine's build) only where one exists: an Intel Mac has no host in any build.
package splice.codemode.nativehost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.upstream.codemode.availability.CodeModeAvailability

class NativeHostReadinessTest {

    @Test
    fun `the machine that made this build can run code mode on it`() {
        val here = NativeHostReadiness()

        assertEquals(CodeModeAvailability.Available, here.availability())
        assertTrue(here.pinnedForThisMachine())
    }

    @Test
    fun `every machine a release has a jar for is one another build holds a host for`() {
        val machines = listOf(
            "Linux" to "amd64",
            "Linux" to "aarch64",
            "Mac OS X" to "aarch64",
            "Windows 11" to "amd64",
        )

        machines.forEach { (os, arch) ->
            assertTrue(NativeHostReadiness(os = os, arch = arch).pinnedForThisMachine(), "$os on $arch")
        }
    }

    @Test
    fun `an Intel Mac has no host in this build or any other`() {
        val intelMac = NativeHostReadiness(os = "Mac OS X", arch = "x86_64")

        val said = "This splice artifact has no pinned native code-mode host for darwin-amd64"
        assertEquals(CodeModeAvailability.Unavailable(said), intelMac.availability())
        assertFalse(intelMac.pinnedForThisMachine())
    }

    @Test
    fun `a processor no host targets has none in any build`() {
        val riscv = NativeHostReadiness(os = "Linux", arch = "riscv64")

        assertEquals(
            CodeModeAvailability.Unavailable("Unsupported native code-mode architecture: riscv64"),
            riscv.availability(),
        )
        assertFalse(riscv.pinnedForThisMachine())
    }
}
