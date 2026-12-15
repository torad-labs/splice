package splice.app.gym

import java.time.Instant

/** A PID can be reused. Never adopt its replacement or accept a process of unknown provenance. */
internal class GymLauncher private constructor(
    val process: ProcessHandle,
    private val start: Instant,
    private val user: String,
) {
    fun live(): Boolean {
        val current = ProcessHandle.of(process.pid()).orElse(null) ?: return false
        val info = current.info()
        return current.isAlive && info.startInstant().orElse(null) == start && info.user().orElse(null) == user
    }

    object Capture {
        fun of(pid: Long): GymLauncher? {
            val daemon = ProcessHandle.current()
            val user = daemon.info().user().orElse(null) ?: return null
            val handle = ProcessHandle.of(pid).filter { pid > 1 && it != daemon && it.isAlive }.orElse(null)
            val birth = handle?.info()?.startInstant()?.orElse(null) ?: return null
            return GymLauncher(handle, birth, user).takeIf { it.live() }
        }
    }
}
