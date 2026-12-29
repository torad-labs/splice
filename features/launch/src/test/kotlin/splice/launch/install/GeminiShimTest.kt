package splice.launch.install

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.wrap.WrapStateStore
import splice.client.wrap.WrappedHead
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.storage.config.InstallPaths
import java.nio.file.Files
import java.nio.file.Path

class GeminiShimTest {
    @Test
    fun `the shim follows a wrapped Claude update without a parser or a new lay`(@TempDir home: Path) =
        UserHome.within(home) {
            val bin = Files.createDirectories(home.resolve("bin"))
            val share = Files.createDirectories(home.resolve("share"))
            val state = Files.createDirectories(home.resolve("state"))
            val vars = mapOf(
                "HOME" to home.toString(),
                "SPLICE_BIN_DIR" to bin.toString(),
                "SPLICE_SHARE_DIR" to share.toString(),
                "SPLICE_STATE_DIR" to state.toString(),
            )
            val env = EnvReader { vars[it] }
            val shim = GeminiShim(env, share.resolve("missing/seatd-pipe"))
            assertEquals(GeminiShimLaid.Written(shim.path()), shim.lay())
            val store = WrapStateStore(state.resolve("claude-head-wrap.json"))
            val wrap = WrappedHead(home, InstallPaths(envReader = env), store)
            val launcher = Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\nexit 99\n")
            check(launcher.toFile().setExecutable(true))
            val link = bin.resolve("claude")
            for (version in listOf("first", "updated")) {
                val stub = "#!/bin/sh\nprintf '%s' \"$version:\$1\"\n"
                val real = Files.writeString(home.resolve("Claude's $version"), stub)
                check(real.toFile().setExecutable(true))
                Files.deleteIfExists(link)
                Files.createSymbolicLink(link, real)
                if (version == "first") {
                    wrap.wrap()
                    // At upgrade an older wrap has the JSON record but not the executable link.
                    Files.delete(state.resolve("claude-unwrapped"))
                }
                wrap.reconcile()
                assertTrue(Files.isSameFile(link, launcher))
                val child = ProcessBuilder(shim.path().toString(), "argument with spaces").redirectErrorStream(true)
                    .apply {
                        environment().clear()
                        environment().putAll(vars)
                        environment()["PATH"] = bin.toString()
                        environment()["PERL5OPT"] = "-MNoSuchModuleInThisFixture"
                    }.start()
                assertEquals("$version:argument with spaces", child.inputStream.bufferedReader().readText())
                assertEquals(0, child.waitFor())
            }
            wrap.unwrap()
            assertFalse(Files.isSymbolicLink(state.resolve("claude-unwrapped")))
        }

    @Test
    fun `the shim runs the pinned translator but never sends a Gemini Code selection to Claude`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val share = home.resolve("share's files")
        val pipe = share.resolve("seatd/fixture/seatd-pipe")
        val bin = home.resolve("bin")
        val claude = bin.resolve("claude")
        val vars = mapOf(
            "SPLICE_BIN_DIR" to bin.toString(),
            "SPLICE_SHARE_DIR" to share.toString(),
            "HOME" to home.toString(),
        )
        val env = EnvReader { vars[it] }
        val shim = GeminiShim(env, pipe)
        for (prog in listOf(pipe, claude)) {
            Files.createDirectories(prog.parent)
            val stub = "#!/bin/sh\nprintf '%s\\n' \"\$@\" > argv\nprintf '%s' \"\$ANTHROPIC_AUTH_TOKEN\" > credential\n"
            Files.writeString(prog, stub)
            check(prog.toFile().setExecutable(true))
        }
        assertFalse(shim.current())
        assertEquals(GeminiShimLaid.Written(shim.path()), shim.lay())
        assertFalse(Files.readString(shim.path()).contains("desktop acp"))
        val model = "claude-antigravity--test"
        val words = listOf("--model", model, "one word pair")
        val withBin = "$bin:/usr/bin:/bin"
        fun run(entry: String, path: String, given: List<String> = words): Process =
            ProcessBuilder(listOf(shim.path().toString()) + given).directory(home.toFile())
                .redirectErrorStream(true).apply {
                    environment().clear()
                    environment().putAll(vars)
                    environment()["ANTHROPIC_AUTH_TOKEN"] = "test-door"
                    environment()["PATH"] = "${shim.path().parent}:$path"
                    environment()["CLAUDE_CODE_ENTRYPOINT"] = entry
                }.start()

        val argv = home.resolve("argv")
        assertEquals(0, run("claude-desktop-3p", withBin).waitFor())
        assertEquals(listOf("--agy") + words, Files.readAllLines(argv))
        assertEquals(0, run("local-agent", withBin).waitFor())
        assertEquals(words, Files.readAllLines(argv))
        assertEquals("test-door", Files.readString(home.resolve("credential")))
        Files.delete(argv)
        Files.delete(pipe)
        for (path in listOf(withBin, "/usr/bin:/bin")) {
            val child = run("claude-desktop-3p", path)
            val help = child.inputStream.bufferedReader().readText()
            assertEquals(1, child.waitFor(), help)
            assertTrue("seatd-pipe --agy" in help && "splice doctor" in help, help)
            assertFalse(Files.exists(argv))
        }
        // With no translator, a Gemini model named only in another option's value or in the prompt still runs Claude.
        for (text in listOf("--system-prompt", "--append-system-prompt", "--agents", "-n", "--add-dir", "--")) {
            val given = listOf(text, "--model=$model")
            assertEquals(0, run("claude-desktop-3p", withBin, given).waitFor(), text)
            assertEquals(given, Files.readAllLines(argv))
            Files.delete(argv)
        }
        assertTrue(shim.current())
        assertEquals(GeminiShimLaid.Current, shim.lay())
        val next = GeminiShim(env, share.resolve("seatd/next/seatd-pipe"))
        assertFalse(next.current(), "upgrade must replace the old version path")
        assertEquals(GeminiShimLaid.Written(shim.path()), next.lay())
        assertFalse(shim.current())
    }
}
