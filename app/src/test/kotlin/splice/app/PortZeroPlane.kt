package splice.app

import kotlinx.coroutines.runBlocking
import splice.app.control.ControlServer
import splice.app.control.SilentHeadProbes

/** Serves a test's own control plane with no heads, on a port the system picks as it binds. */
internal object PortZeroPlane {
    /** Starts [plane], gives [check] its server, then stops the server, its probes and its performance store. */
    fun serve(plane: ControlPlane, check: (ControlServer) -> Unit) {
        try {
            val server = checkNotNull(
                runBlocking {
                    plane.start(
                        controlPort = 0,
                        heads = emptyMap(),
                        failedHeads = { 0 },
                        headCount = 0,
                        probes = SilentHeadProbes,
                    )
                },
            ) { "the control plane did not bind" }
            try {
                check(server)
            } finally {
                server.stop()
            }
        } finally {
            plane.cancelProbes()
            runBlocking { plane.performance.close() }
        }
    }
}
