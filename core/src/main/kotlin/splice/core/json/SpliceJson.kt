// Shared immutable kotlinx.serialization.json.Json codecs for production Kotlin.
//
// WHY THIS EXISTS. 194 files constructed separate `Json { ... }` instances (121 identical
// `Json { ignoreUnknownKeys = true }` copies). Reusing a single immutable codec avoids drift
// and is enforced by the `kt-no-new-json-builder` ratchet.
package splice.core.json

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

public object SpliceJson {
    /** Standard tolerant decoder for upstream/local JSON payloads that may carry additive fields. */
    @OptIn(ExperimentalSerializationApi::class)
    public val ignoreUnknown: Json = Json {
        ignoreUnknownKeys = true
        // Like WireJson, preserve the pre-1.12 wire format. An opaque tool argument or a trace
        // field can exceed 400 levels even when the message fits its transport budget.
        maxNestingDepth = Int.MAX_VALUE
    }

    /** Human-edited JSON files use two spaces; preserve neighboring entries verbatim as tree values. */
    public val pretty: Json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    /** Encode only what is set: defaults and nulls omitted, the form splice.toml writes. */
    public val sparseTree: Json = Json {
        encodeDefaults = false
        explicitNulls = false
    }
}
