package splice.diagnostics.probe

import splice.upstream.transport.LocalHttp

/** Binds the current request headers to a reusable probe client. */
public fun interface HealthHttp {
    public fun with(headers: Map<String, String>): LocalHttp
}
