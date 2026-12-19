// NEW: attaches the control plane's generic mode adapters to the daemon's server-mode listener and head factory.
package splice.app.modes

import splice.app.ControlPlane
import splice.app.head.HeadServerFactory
import splice.app.server.DaemonServer

internal object ModeWiring {
    fun factory(factory: HeadServerFactory, controlPlane: ControlPlane) {
        factory.modePolicies = controlPlane.modePolicies
        factory.lifecycleSource = controlPlane.modeLifecycle
    }

    fun server(server: DaemonServer, controlPlane: ControlPlane) {
        server.policyResolver = controlPlane.modePolicies
        server.lifecycleSource = controlPlane.modeLifecycle
    }
}
