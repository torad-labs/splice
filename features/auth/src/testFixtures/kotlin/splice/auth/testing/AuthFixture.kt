package splice.auth.testing

import splice.accounts.signin.LoginStatus
import splice.auth.AuthProbeLoop
import splice.auth.LoginSessions

suspend fun AuthProbeLoop.runProbe() = probeOnce()

fun LoginSessions.loginStatus(id: String): LoginStatus? = poll(id)
