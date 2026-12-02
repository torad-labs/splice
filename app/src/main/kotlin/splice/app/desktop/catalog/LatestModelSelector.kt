// Deterministic "Latest only" model selector for per-provider gateway serving policy.
// Groups a provider's discovered model IDs by model family (preserving namespace, tier, and functional variants like
// -mini, -codex, -reasoning, -highspeed, -contributor, -256k while separating version numbers, date stamps, and
// prerelease tags) and picks the single newest model ID in each family.
package splice.app.desktop.catalog

import splice.core.model.ModelTierSuffix

/** Selects the newest version/generation per model family from a provider's discovered model IDs. */
internal class LatestModelSelector {
    /** Returns the canonical stripped model IDs chosen as latest, one per detected model family. */
    fun select(modelIds: List<String>): Set<String> {
        if (modelIds.isEmpty()) return emptySet()
        return modelIds
            .map { ModelTierSuffix.strip(it).trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .mapIndexed(::parse)
            .groupBy { it.familyKey }
            .values
            .map { group -> group.reduce(::pickNewer).rawId }
            .toSet()
    }

    private fun parse(order: Int, rawId: String): ParsedModel {
        val lower = rawId.lowercase()
        val slash = lower.indexOf('/')
        val namespace = if (slash >= 0) lower.substring(0, slash) else ""
        val name = if (slash >= 0) lower.substring(slash + 1) else lower
        val acc = ParseState()
        name.split(TOKEN_SPLIT).filter { it.isNotEmpty() }.forEach { classifyToken(it, acc) }
        val familyBody = acc.familyTokens.joinToString("-").ifEmpty { name }
        val familyKey = if (namespace.isNotEmpty()) "$namespace/$familyBody" else familyBody
        return ParsedModel(rawId, familyKey, acc.version, acc.dates, acc.explicitLatest, acc.prerelease, order)
    }

    private fun classifyToken(token: String, acc: ParseState) {
        when {
            token == LATEST_TAG -> acc.explicitLatest = true
            token in PRERELEASE_TAGS -> acc.prerelease = true
            EIGHT_DIGIT_DATE.matches(token) -> acc.dates += token.toInt()
            acc.seenVersion && FOUR_DIGIT_DATE.matches(token) -> acc.dates += token.toInt()
            PURE_VERSION.matches(token) -> {
                acc.seenVersion = true
                appendVersion(acc.version, token)
            }
            else -> parsePrefixedOrWord(token, acc)
        }
    }

    private fun parsePrefixedOrWord(token: String, acc: ParseState) {
        val match = PREFIXED_VERSION.matchEntire(token)
        if (match == null) {
            acc.familyTokens += token
        } else {
            acc.familyTokens += match.groupValues[1]
            appendVersion(acc.version, match.groupValues[2])
            acc.seenVersion = true
        }
    }

    private fun appendVersion(into: MutableList<Int>, text: String) {
        text.split('.').forEach { part -> part.toIntOrNull()?.let(into::add) }
    }

    private fun pickNewer(current: ParsedModel, candidate: ParsedModel): ParsedModel =
        if (compareModels(candidate, current) > 0) candidate else current

    private fun compareModels(a: ParsedModel, b: ParsedModel): Int {
        val byVersion = compareVersions(a.version, b.version)
        val unversioned = a.version.isEmpty() && b.version.isEmpty()
        return when {
            byVersion != 0 -> byVersion
            unversioned && a.explicitLatest != b.explicitLatest -> boolOrder(a.explicitLatest)
            a.prerelease != b.prerelease -> boolOrder(!a.prerelease)
            else -> compareTieBreakers(a, b)
        }
    }

    private fun compareTieBreakers(a: ParsedModel, b: ParsedModel): Int {
        val byDate = compareDates(a.dates, b.dates)
        return when {
            byDate != 0 -> byDate
            a.explicitLatest != b.explicitLatest -> boolOrder(a.explicitLatest)
            else -> b.order.compareTo(a.order)
        }
    }

    private fun compareVersions(a: List<Int>, b: List<Int>): Int = when {
        a.isEmpty() && b.isEmpty() -> 0
        a.isEmpty() -> -1
        b.isEmpty() -> 1
        else -> compareIntLists(a, b)
    }

    private fun compareDates(a: List<Int>, b: List<Int>): Int = when {
        a.isEmpty() && b.isEmpty() -> 0
        // At equal major/minor version, prefer the undated canonical alias over a dated snapshot.
        a.isEmpty() -> 1
        b.isEmpty() -> -1
        else -> compareIntLists(a, b)
    }

    private fun compareIntLists(a: List<Int>, b: List<Int>): Int {
        val length = maxOf(a.size, b.size)
        return (0 until length)
            .map { idx -> a.getOrElse(idx) { 0 }.compareTo(b.getOrElse(idx) { 0 }) }
            .firstOrNull { it != 0 } ?: 0
    }

    private fun boolOrder(preferred: Boolean): Int = if (preferred) 1 else -1
}

private class ParseState {
    val familyTokens = mutableListOf<String>()
    val version = mutableListOf<Int>()
    val dates = mutableListOf<Int>()
    var explicitLatest = false
    var prerelease = false
    var seenVersion = false
}

private data class ParsedModel(
    val rawId: String,
    val familyKey: String,
    val version: List<Int>,
    val dates: List<Int>,
    val explicitLatest: Boolean,
    val prerelease: Boolean,
    val order: Int,
)

private val TOKEN_SPLIT = Regex("[-_]+")
private val PURE_VERSION = Regex("^\\d+(?:\\.\\d+)*$")
private val PREFIXED_VERSION = Regex("^([a-z]{1,2})(\\d+(?:\\.\\d+)*)$")
private val EIGHT_DIGIT_DATE = Regex("^20\\d{6}$")
private val FOUR_DIGIT_DATE = Regex("^(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])$")
private const val LATEST_TAG = "latest"
private val PRERELEASE_TAGS = setOf("preview", "beta", "alpha", "exp", "experimental")
