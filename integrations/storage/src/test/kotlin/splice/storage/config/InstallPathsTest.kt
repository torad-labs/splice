// NEW: OSS-D R5 — `splice install` and install.sh must agree on SPLICE_BIN_DIR/SPLICE_SHARE_DIR.
// Env is faked via the injected reader seam (JVM cannot setenv).
package splice.storage.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.util.JsonScalars
import splice.storage.install.seatdPipePinDocument
import java.nio.file.Paths

class InstallPathsTest {

    @Test
    fun `env overrides win over the home defaults`() {
        val profile = mapOf("SPLICE_CONFIG" to "/opt/custom.toml", "SPLICE_CONTROL_PORT" to "4500")
        val env = profile + mapOf(
            "SPLICE_BIN_DIR" to "/opt/bin",
            "SPLICE_SHARE_DIR" to "/opt/share/splice",
            "ANTHROPIC_API_KEY" to "synthetic-do-not-copy",
        )
        val paths = InstallPaths(envReader = { env[it] })
        assertEquals(Paths.get("/opt/bin"), paths.binDir)
        assertEquals(Paths.get("/opt/share/splice"), paths.shareDir)
        assertEquals(profile, paths.launcherProfile)
    }

    // The version is the release pin bundled from tools/release/seatd.json, so a new pin needs no edit here.
    @Test
    fun `seatdBin and desktopPipe both resolve inside the pinned version folder`() {
        val version = requireNotNull(JsonScalars.str(seatdPipePinDocument, "version"))
        val paths = InstallPaths(shareOverride = Paths.get("/pinned/share"), envReader = { null })
        assertEquals(Paths.get("/pinned/share/seatd/$version/seatd"), paths.seatdBin)
        assertEquals(Paths.get("/pinned/share/seatd/$version/seatd-pipe"), paths.desktopPipe)
    }
}
