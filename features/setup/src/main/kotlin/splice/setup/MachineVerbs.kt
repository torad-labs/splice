// The commands that say how splice stands on this machine and sign it in, as :app's command table calls them.
package splice.setup

import splice.core.util.EnvReader
import splice.setup.auth.KeyCommand
import splice.setup.auth.LoginCommand
import splice.setup.auth.RotateKeyCommand
import splice.setup.status.ConsoleCommand
import splice.setup.status.ConsolePilotCommand
import splice.setup.status.StatusCommand
import splice.storage.config.KeyStorePath
import splice.storage.config.RunningJar

/** Which login `splice login` adds: [provider]'s, under [label] when one is given. */
public data class LoginAsk(val provider: String?, val label: String?, val discard: Boolean, val openBrowser: Boolean)

public class MachineVerbs(private val host: SetupHost, private val env: EnvReader) {
    /** `splice status`; [jar] is the one this process runs. */
    public fun status(jar: RunningJar): Unit = StatusCommand(host.out, host.err, jar).status(env)

    public fun console(openBrowser: Boolean): Boolean =
        ConsoleCommand(out = host.out).open(env, host.daemon, host.err, openBrowser)

    public fun consolePilot(args: List<String>): Int =
        ConsolePilotCommand(env, host.out, host.err, host.recovery).run(args)

    public fun key(args: List<String>): Boolean = KeyCommand(host.out, host.err, {
        KeyStorePath.defaultPath(env)
    }).key(args)

    public fun rotateKey(): Int = RotateKeyCommand(env, host.out, host.err, host.daemon).run()

    public suspend fun login(ask: LoginAsk): Boolean =
        LoginCommand(host, env).login(ask.provider, ask.label, ask.discard, ask.openBrowser)
}
