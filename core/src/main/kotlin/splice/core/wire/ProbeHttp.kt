package splice.core.wire

/** A diagnostic request uses the same transport as a real turn. Null means the runtime did not answer. */
public fun interface ProbeHttp {
    public operator fun invoke(method: String, url: String, body: String?): ProbeHttpReply?
}

/** Both daemon reads and local-runtime probes need the actual status, including refusals. */
public interface ProbeHttpReply {
    public val status: Int
    public val body: String
}
