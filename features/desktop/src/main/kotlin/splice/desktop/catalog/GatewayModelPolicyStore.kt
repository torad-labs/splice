package splice.desktop.catalog

import splice.core.util.LogSink
import splice.models.catalog.GatewayModelPolicy
import splice.storage.io.FileStateRecords
import java.nio.file.Path

/** Live source of the current [GatewayModelPolicy], read per request without caching. */
public fun interface GatewayModelPolicySource {
    public operator fun invoke(): GatewayModelPolicy
}

/** Atomic owner-only persistence for `<state>/gateway-models.json`. */
public class GatewayModelPolicyStore(
    stateDir: Path,
    log: LogSink,
) : FileStateRecords<GatewayModelPolicy>(
    stateDir.resolve(GATEWAY_MODELS_FILE),
    GatewayModelPolicy.serializer(),
    GatewayModelPolicy(),
    "gateway-models",
    log,
)

internal const val GATEWAY_MODELS_FILE: String = "gateway-models.json"
