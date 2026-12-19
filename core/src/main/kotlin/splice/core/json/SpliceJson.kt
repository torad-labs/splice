// Shared immutable kotlinx.serialization.json.Json codecs for production Kotlin.
//
// WHY THIS EXISTS. 194 files constructed separate `Json { ... }` instances (121 identical
// `Json { ignoreUnknownKeys = true }` copies). Reusing a single immutable codec avoids drift
// and is enforced by the `kt-no-new-json-builder` ratchet.
package splice.core.json

import kotlinx.serialization.json.Json

public object SpliceJson {
    /** Standard tolerant decoder for upstream/local JSON payloads that may carry additive fields. */
    public val ignoreUnknown: Json = Json { ignoreUnknownKeys = true }
}
