package splice.dialect.responses.request

import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesRequestControlQuirks

/** A head with xAI's smallest image edge and one with none, and what the first says of an image it leaves out. */
internal object ImageFloorFixture {
    const val FLOOR_REASON = "image edge below this backend's 8px minimum"

    val FLOORED = ResponsesQuirks(
        providerTag = "claude-grok",
        lite = ResponsesLiteQuirks(),
        request = ResponsesRequestControlQuirks(minImageEdgePx = 8),
    )
    val PLAIN = ResponsesQuirks(providerTag = "claudex", lite = ResponsesLiteQuirks())

    fun png(w: Int, h: Int): String = TestResponsePhotos.encode("png", w, h)
}
