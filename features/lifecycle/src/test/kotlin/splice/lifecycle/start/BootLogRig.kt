// What a failed cold start prints of the boot log under one home.
package splice.lifecycle.start

import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.daemonclient.DaemonHealth
import splice.storage.config.RunningJar
import java.nio.file.Path

internal object BootLogRig {
    fun printedFrom(home: Path): String {
        val printed = StringBuilder()
        UserHome.within(home) {
            DaemonSpawn(TerminalOutput(printed::appendLine), DaemonHealth(), RunningJar { null }).printBootLogTail()
        }
        return printed.toString()
    }
}
