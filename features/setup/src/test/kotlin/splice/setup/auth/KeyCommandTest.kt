// NEW: `splice key set|list|unset` over an injected hermetic KeyStore. The masked console path
// is untestable here (System.console is null under surefire) — --value and --stdin are the
// scripted routes, and the console-null branch must point at them.
package splice.setup.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.setup.TestHost
import splice.storage.config.KeyStore
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class KeyCommandTest {

    private fun store(tmp: Path) = KeyStore(tmp.resolve("keys.toml"))

    // DR-40 gap 2 (codex, redo 2): in a CLI process nothing installs DaemonLog, so a store built
    // with the old default sink swallowed the UNREADABLE warning and `splice key list` reported
    // "no keys stored" against a corrupt store. This drives the PRODUCTION default chain — no
    // injected store; only the path source is swapped for hermeticity — so a mutant that drops
    // cliStoreSink from the in-body default dies here (the first version injected an already-wired
    // store and the default-arg mutant survived, codex's replay catch).
    @Test
    fun `key list surfaces an unreadable store on stderr, not a silent empty`(@TempDir tmp: Path) {
        val externalDir = Files.createDirectories(tmp.resolve("external"))
        val path = externalDir.resolve("keys.toml")
        KeyStore(path).write("OPENROUTER_API_KEY", "sk-a")
        Files.setPosixFilePermissions(externalDir, PosixFilePermissions.fromString("---------"))
        val stderr = ByteArrayOutputStream()
        val realErr = System.err
        System.setErr(PrintStream(stderr, true))
        try {
            val ok = KeyCommand(TestHost.out, TestHost.err, storePath = { path }).key(listOf("list"))
            assertTrue(ok, "list still succeeds — degraded display, loud diagnosis")
        } finally {
            System.setErr(realErr)
            Files.setPosixFilePermissions(externalDir, PosixFilePermissions.fromString("rwx------"))
        }
        assertTrue(
            stderr.toString().contains("UNREADABLE"),
            "the CLI must surface the corrupt-vs-empty warning on stderr, got '${stderr.toString().trim()}'",
        )
    }

    @Test
    fun `set --value stores and list shows the name`(@TempDir tmp: Path) {
        val s = store(tmp)
        assertTrue(
            KeyCommand(TestHost.out, TestHost.err).key(listOf("set", "OPENROUTER_API_KEY", "--value", "sk-or-abc"), s),
        )
        assertEquals("sk-or-abc", s.read("OPENROUTER_API_KEY"))
        val listed = mutableListOf<String>()
        assertTrue(KeyCommand({ listed += it }, TestHost.err).key(listOf("list"), s))
        assertEquals(listOf("OPENROUTER_API_KEY = stored"), listed)

        assertTrue(
            KeyCommand(TestHost.out, TestHost.err).key(listOf("set", "OPENROUTER_API_KEY", "--value", "--stdin"), s),
        )
        assertEquals("--stdin", s.read("OPENROUTER_API_KEY"), "the word after --value is the value")
    }

    @Test
    fun `set without value and without console fails with guidance`(@TempDir tmp: Path) {
        val s = store(tmp)
        val said = mutableListOf<String>()
        assertFalse(KeyCommand(TestHost.out, { said += it }).key(listOf("set", "OPENROUTER_API_KEY"), s))
        assertTrue("--stdin" in said.single() && "--value" in said.single(), said.toString())
        assertEquals(null, s.read("OPENROUTER_API_KEY"))
    }

    @Test
    fun `set rejects invalid env names`(@TempDir tmp: Path) {
        val s = store(tmp)
        assertFalse(KeyCommand(TestHost.out, TestHost.err).key(listOf("set", "not-a-name", "--value", "x"), s))
        assertTrue(s.names().isEmpty())
    }

    @Test
    fun `unset removes and reports`(@TempDir tmp: Path) {
        val s = store(tmp)
        KeyCommand(TestHost.out, TestHost.err).key(listOf("set", "OPENROUTER_API_KEY", "--value", "sk-or-abc"), s)
        assertTrue(KeyCommand(TestHost.out, TestHost.err).key(listOf("unset", "OPENROUTER_API_KEY"), s))
        assertEquals(null, s.read("OPENROUTER_API_KEY"))
    }

    @Test
    fun `unknown subcommand is a usage error`(@TempDir tmp: Path) {
        assertFalse(KeyCommand(TestHost.out, TestHost.err).key(listOf("frobnicate"), store(tmp)))
    }

    // V4-309: each sub-verb takes only the words it names. `unset FOO --help` removed FOO and
    // `set FOO --value V --help` stored V, because only the first word was ever checked.
    @Test
    fun `a word key does not name prints usage and leaves the store as it was`(@TempDir tmp: Path) {
        val s = store(tmp)
        s.write("OPENROUTER_API_KEY", "sk-kept")
        val ran = listOf(
            listOf("unset", "OPENROUTER_API_KEY", "--help"),
            listOf("set", "OPENROUTER_API_KEY", "--value", "sk-new", "--help"),
            listOf("set", "OPENROUTER_API_KEY", "--value", "sk-new", "--value", "sk-other"),
            listOf("list", "-h"),
            listOf("unset", "-h"),
        ).filter { KeyCommand(TestHost.out, TestHost.err).key(it, s) }
        assertEquals(emptyList<List<String>>(), ran, "argv key ran despite a word it does not name")
        assertEquals("sk-kept", s.read("OPENROUTER_API_KEY"), "a refused argv never touches the stored key")
    }

    // V4-222: KeyStore REFUSES a write with check() — an IllegalStateException — when keys.toml is
    // unreadable or a peer holds its lock. runCatchingCancellable does not catch that type, so `set`
    // ended in an uncaught exception and a stack trace, and `unset` had no catch at all.
    @Test
    fun `set and unset on an unreadable store end in the CLI's own message`(@TempDir tmp: Path) {
        val s = store(tmp)
        s.write("OPENROUTER_API_KEY", "sk-kept")
        Files.setPosixFilePermissions(s.path, PosixFilePermissions.fromString("---------"))
        val stderr = ByteArrayOutputStream()
        val realErr = System.err
        System.setErr(PrintStream(stderr, true))
        val (set, unset) = try {
            KeyCommand(TestHost.out, TestHost.err).key(listOf("set", "OPENROUTER_API_KEY", "--value", "sk-new"), s) to
                KeyCommand(TestHost.out, TestHost.err).key(listOf("unset", "OPENROUTER_API_KEY"), s)
        } finally {
            System.setErr(realErr)
            Files.setPosixFilePermissions(s.path, PosixFilePermissions.fromString("rw-------"))
        }
        val said = stderr.toString()
        assertFalse(set, "a refused set is a failed verb")
        assertFalse(unset, "a refused unset is a failed verb")
        assertTrue(said.contains("splice key set: keys.toml unreadable"), said)
        assertTrue(said.contains("splice key unset: keys.toml unreadable"), said)
        assertEquals("sk-kept", s.read("OPENROUTER_API_KEY"), "the refused writes kept what the store held")
    }
}
