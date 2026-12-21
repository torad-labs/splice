// NEW: the launch hooks' session read/write contracts arrive together without widening the mount.
package splice.app.control.mount

import splice.app.control.LaunchMountPorts
import splice.app.desktop.DOOR_PATH
import splice.client.desktop.GATEWAY_BASE_URL
import splice.core.client.FOREGROUND_OWNER_ENV
import splice.core.client.ForegroundToolActivity
import splice.launch.recipe.LaunchProof
import splice.launch.resume.SessionStarts
import splice.sessions.registry.SessionSource
import splice.sessions.teams.TeamRuleBinding
import splice.storage.config.StatePaths

internal class LaunchSessions(
    val source: SessionSource?,
    private val ports: LaunchMountPorts,
    val statePaths: StatePaths,
) {
    /** Only this daemon's own door can receive a grant. Remote recipes and browser keys get no proof. */
    fun proof(guard: ControlGuard): LaunchProof = LaunchProof { call, recipe ->
        val door = "http://127.0.0.1:${call.request.local.localPort}$DOOR_PATH"
        if (recipe.env[GATEWAY_BASE_URL] != door || !guard.managementOwner(call)) return@LaunchProof null
        val owner = recipe.env[FOREGROUND_OWNER_ENV] ?: return@LaunchProof null
        val stored = ports.modLaunches?.stored(owner) ?: return@LaunchProof null
        val launch = stored.launch
        val tagged = ports.modRunner?.events?.tags?.claim(launch)
        ports.modeLaunchClaims?.claim(launch, tagged, stored.isAlive()) ?: tagged
    }

    val activity: ForegroundToolActivity = ForegroundToolActivity { call -> ports.turns.foreground?.record(call) }

    /** A session's start, for Teams' binding by rule; the store is read when the hook fires, as it is wired late. */
    val starts: SessionStarts = SessionStarts { head, session, cwd ->
        ports.teams?.let { TeamRuleBinding(it, source).started(head, session, cwd) }
    }
}
