// One `splice` verb run as the installed command runs it: a child JVM on the app's main class, under a HOME of its own
// and with no splice selector in its environment.
package splice.app.cli

import splice.core.testing.TestPorts
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal data class VerbRan(val exit: Int, val output: String)

/** [extra] is set over the child's environment last: a PATH of the test's own, or a variable the verb reads. */
internal class SpliceVerb(private val tmp: Path, private val extra: Map<String, String> = emptyMap()) {
    val home: Path = Files.createDirectories(tmp.resolve("home"))

    fun run(vararg args: String): VerbRan {
        val output = tmp.resolve("verb.out")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            *args,
        ).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment().apply {
            keys.removeIf { key -> SELECTORS.any(key::startsWith) }
            put("HOME", home.toString())
            put("NO_COLOR", "1")
            put("SPLICE_NONINTERACTIVE", "1")
            // A port nothing listens on, so the verb finds no daemon.
            put("SPLICE_CONTROL_PORT", TestPorts.reserve().toString())
            putAll(extra)
        }
        val process = builder.start()
        try {
            check(process.waitFor(VERB_SECONDS, TimeUnit.SECONDS)) { "splice ${args.joinToString(" ")} did not end" }
        } finally {
            process.destroyForcibly()
        }
        return VerbRan(process.exitValue(), Files.readString(output))
    }
}

private val SELECTORS = listOf("SPLICE_", "CLAUDEX_", "CLAUDE_", "XDG_", "CONTROL_")
private const val VERB_SECONDS = 120L
