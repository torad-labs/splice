package splice.head

import splice.core.util.Utf8Digest
import splice.upstream.sse.WireRequest

/** One uncompressed send of [body], as the transport reports it to a trace. */
public fun syntheticWireRequest(
    url: String,
    body: String,
    headers: Map<String, String> = emptyMap(),
): WireRequest = WireRequest(url, headers, body, Utf8Digest().of(body), encoding = null)
