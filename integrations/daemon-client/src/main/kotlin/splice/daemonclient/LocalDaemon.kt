// This machine's daemon as a CLI verb reaches it: the address it listens on and the key that manages it, both resolved
// from [env] each time they are asked, so a verb that outlives a restart follows it.
package splice.daemonclient

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader

/** [errors] receives the one diagnostic a resolution can raise: an unreadable splice.toml. */
public class LocalDaemon(private val env: EnvReader, errors: TerminalOutput) {
    private val settings = DaemonSettings(errors)

    public fun controlPort(): Int = settings.controlPort(env)

    /** [path] on the control plane, which begins with `/`; an empty one is its base. */
    public fun url(path: String): String = "http://127.0.0.1:${controlPort()}$path"

    public fun mgmtKey(): MgmtKeyRead = MgmtKeyFile().read(env)

    /** The management key, or null where there is none or it cannot be read. */
    public fun key(): String? = (mgmtKey() as? MgmtKeyRead.Present)?.key
}
