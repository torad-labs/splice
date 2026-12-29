// NEW: server mode (docs/specs/server-mode.md, F5 and F14). How `[server.export]` and `[server.backup]` each say an
// S3-compatible bucket is reached: at `endpoint` (AWS's own for `region` when none is set), path-style or
// virtual-hosted as `path_style` says.
package splice.server.export

import java.net.URI

internal class BucketAddress(region: String?, endpoint: String?, private val pathStyle: Boolean) {
    private val region = region?.takeIf(String::isNotBlank) ?: DEFAULT_REGION
    private val endpoint =
        URI(endpoint?.takeIf(String::isNotBlank)?.trimEnd('/') ?: "https://s3.${this.region}.amazonaws.com")

    /** Where `bucket/prefix`, as [named], is. */
    fun place(named: String): BucketPlace {
        val bucket = SigV4.Paths.of(named.substringBefore('/'))
        val prefix = named.substringAfter('/', "").trim('/').let { if (it.isEmpty()) "" else SigV4.Paths.of(it) + "/" }
        val base = if (pathStyle) {
            "$endpoint/$bucket/$prefix"
        } else {
            val port = if (endpoint.port == -1) "" else ":${endpoint.port}"
            "${endpoint.scheme}://$bucket.${endpoint.host}$port${endpoint.rawPath.orEmpty()}/$prefix"
        }
        return BucketPlace(URI(base), region)
    }
}

// The region a bucket is signed for when its settings name none: the one S3-compatible stores take by default.
private const val DEFAULT_REGION = "us-east-1"
