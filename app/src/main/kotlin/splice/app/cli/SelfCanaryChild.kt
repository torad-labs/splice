// NEW: how the boot canary launches the candidate jar in a child JVM. It reuses the running jar (or this build's
// classpath in tests) with its own user.home and temp directory, and no JVM options or environment from the parent
// that could point it at the live install.
package splice.app.cli

import splice.desktop.setup.SpliceSelf

private const val DAEMON_ARG = "daemon"

internal fun interface CanaryChild {
    /** The command that runs the candidate daemon in [scratch], or null when the running build cannot be located. */
    fun command(scratch: CanaryScratch): List<String>?
}

internal class SelfCanaryChild(private val recordsArchive: Boolean = false) : CanaryChild {
    override fun command(scratch: CanaryScratch): List<String>? {
        val base = SpliceSelf().command()
        val java = base.firstOrNull() ?: return null
        return listOf(java) + flags(scratch) + base.drop(1) + DAEMON_ARG
    }

    private fun flags(scratch: CanaryScratch): List<String> = listOf(
        "-Duser.home=${scratch.home}",
        "-Djava.io.tmpdir=${scratch.tmp}",
        "-Dfile.encoding=UTF-8",
        "-Dsun.stdout.encoding=UTF-8",
        "-Dsun.stderr.encoding=UTF-8",
        "-Dsplice.noSystemBrowser=1",
    ) + listOf("-XX:ArchiveClassesAtExit=${scratch.archive}").filter { recordsArchive }
}
