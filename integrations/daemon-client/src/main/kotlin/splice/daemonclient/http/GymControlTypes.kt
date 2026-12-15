package splice.daemonclient.http

import splice.core.turn.GYM_SCHEMA
import splice.core.turn.ToolSurfacePolicy

/** Only the verified identity travels on to enrollment, never the native key. */
public sealed class GymKeyVerifyReply {
    public data class Eligible(
        public val keyId: String,
        public val person: String,
        public val command: String,
    ) : GymKeyVerifyReply()

    public data class Refused(public val reason: String) : GymKeyVerifyReply()

    public data class HttpError(public val status: Int, public val code: String?) : GymKeyVerifyReply()

    public data class TransportFailure(public val detail: String) : GymKeyVerifyReply()
}

public data class GymEnrollIdentity(
    public val runId: String,
    public val episodeId: String,
    public val sessionId: String,
    public val launchOwner: String,
)

public data class GymEnrollPrincipal(
    public val keyId: String,
    public val person: String,
    public val command: String,
)

public data class GymEnrollRequest(
    public val identity: GymEnrollIdentity,
    public val principal: GymEnrollPrincipal,
    public val launcherPid: Long,
    public val queueCapacity: Int,
    public val ingress: String = "native_chat",
    public val toolPolicy: ToolSurfacePolicy? = null,
)

/** A validated v1 receipt. Support and a refusal reason are mutually exclusive by construction. */
public data class GymEnrollReceipt(
    public val runId: String,
    public val episodeId: String,
    public val producerEpoch: String,
    public val proof: String,
    public val ingress: String,
    public val reason: String?,
    public val toolPolicyDigest: String? = null,
) {
    public val schema: String get() = GYM_SCHEMA
    public val supported: Boolean get() = reason == null

    // The proof authenticates later requests. It does not belong in a printed reply or a failed assertion.
    public override fun toString(): String = "GymEnrollReceipt(episodeId=$episodeId, supported=$supported)"
}

public sealed class GymEnrollReply {
    public data class Enrolled(public val receipt: GymEnrollReceipt) : GymEnrollReply()

    /** The existing binding may belong to another launch. Do not revoke it. */
    public data class Conflict(public val code: String?) : GymEnrollReply()

    public data class Rejected(public val status: Int, public val code: String?) : GymEnrollReply()

    public data class Malformed(public val detail: String) : GymEnrollReply()

    /** The request may have taken effect. It is not safe to send it again. */
    public data class Uncertain(public val detail: String) : GymEnrollReply()

    public data class NotConnected(public val detail: String) : GymEnrollReply()
}

public sealed class GymStreamOpenReply {
    public class Opened(public val stream: GymEventStream) : GymStreamOpenReply()

    public data class Unavailable(public val status: Int, public val code: String?) : GymStreamOpenReply()

    public data class TransportFailure(public val detail: String) : GymStreamOpenReply()
}

public sealed class GymStreamChunk {
    public class Line(public val rawBytesWithLf: ByteArray, public val textWithoutLf: String) : GymStreamChunk()

    public data object Eof : GymStreamChunk()

    public data class ProtocolError(public val reason: String) : GymStreamChunk()

    public data class IoError(public val detail: String) : GymStreamChunk()
}

public sealed class GymMutationReply {
    public data class Ok(public val episodeId: String, public val status: String) : GymMutationReply()

    public data object NotFound : GymMutationReply()

    public data class Conflict(public val code: String?) : GymMutationReply()

    public data class Rejected(public val status: Int, public val code: String?) : GymMutationReply()

    public data class Malformed(public val detail: String) : GymMutationReply()

    public data class TransportFailure(public val detail: String) : GymMutationReply()
}
