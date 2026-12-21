package splice.upstream.transport

/** Binds the current request headers to a reusable probe client. */
public fun interface HealthHttp {
    public fun with(headers: Map<String, String>): LocalHttp
}
