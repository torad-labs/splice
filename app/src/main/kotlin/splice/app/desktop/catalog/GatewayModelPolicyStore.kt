package splice.app.desktop.catalog

import splice.app.desktop.record.StateRecords
import splice.core.util.LogSink
import splice.models.catalog.GatewayModelPolicy
import java.nio.file.Path

/** Live source of the current [GatewayModelPolicy], read per request without caching. */
internal fun interface GatewayModelPolicySource {
    operator fun invoke(): GatewayModelPolicy
}

/** Atomic owner-only persistence for `<state>/gateway-models.json`. */
internal class GatewayModelPolicyStore(
    stateDir: Path,
    log: LogSink,
) : StateRecords<GatewayModelPolicy>(
    stateDir.resolve(GATEWAY_MODELS_FILE),
    GatewayModelPolicy.serializer(),
    GatewayModelPolicy(),
    "gateway-models",
    log,
)

internal const val GATEWAY_MODELS_FILE = "gateway-models.json"
