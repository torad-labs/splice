package splice.app.gym.supervisor

import splice.core.util.EnvReader

private const val LOOPBACK = "127.0.0.1,localhost,::1"

internal object GymSupervisorEnv {
    private val names = listOf("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL", "LC_CTYPE", "TZ", "TERM")

    fun clean(env: EnvReader, vararg secrets: String): List<String> = buildList {
        for (name in names) {
            val value = env(name) ?: continue
            if ('\u0000' !in value && secrets.none { it in value }) add("$name=$value")
        }
        add("NO_PROXY=$LOOPBACK")
        add("no_proxy=$LOOPBACK")
    }
}
