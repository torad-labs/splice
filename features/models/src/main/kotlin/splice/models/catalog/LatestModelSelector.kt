// Deterministic "Latest only" model selector for per-provider gateway serving policy.
// Groups a provider's discovered model IDs by model family (preserving namespace, tier, and functional variants like
// -mini, -codex, -reasoning, -highspeed, -contributor, -256k while separating version numbers, date stamps, and
// prerelease tags) and picks the single newest model ID in each family.
package splice.models.catalog

import splice.core.model.ModelTierSuffix

/** Selects the newest version/generation per model family from a provider's discovered model IDs. */
internal class LatestModelSelector {
    /** Returns the canonical stripped model IDs chosen as latest, one per detected model family. [created] is when
     *  the provider says a model came out, in Unix seconds, for each ID it dates. */
    fun select(modelIds: List<String>, created: Map<String, Long> = emptyMap()): Set<String> {
        val createdAt = created.mapKeys { (id, _) -> canonical(id) }
        return modelIds
            .map(::canonical)
            .filter { it.isNotEmpty() }
            .distinct()
            .map { id -> parse(id, createdAt[id]) }
            .groupBy { it.familyKey }
            .values
            .map { family -> newest(family).rawId }
            .toSet()
    }

    private fun canonical(id: String): String = ModelTierSuffix.strip(id).trim()

    private fun parse(rawId: String, created: Long?): ParsedModel {
        val lower = rawId.lowercase()
        val slash = lower.indexOf('/')
        val namespace = if (slash >= 0) lower.substring(0, slash) else ""
        val bare = if (slash >= 0) lower.substring(slash + 1) else lower
        val name = SPLIT_DATES.fold(bare) { text, (written, joined) -> text.replace(written, joined) }
        val acc = ParseState()
        name.split(TOKEN_SPLIT).filter { it.isNotEmpty() }.forEach { classifyToken(it, acc) }
        val familyBody = acc.familyTokens.joinToString("-").ifEmpty { name }
        val familyKey = if (namespace.isNotEmpty()) "$namespace/$familyBody" else familyBody
        return ParsedModel(rawId, familyKey, acc.version, acc.dates, acc.explicitLatest, acc.prerelease, created)
    }

    private fun classifyToken(token: String, acc: ParseState) {
        when {
            token == LATEST_TAG -> acc.explicitLatest = true
            token in PRERELEASE_TAGS -> acc.prerelease = true
            FULL_DATE.matches(token) || MONTH_DAY.matches(token) -> acc.dates += token.toInt()
            // Mistral's 2512 is December 2025: a day of 00 places it in its year beside the full dates.
            YEAR_MONTH.matches(token) -> acc.dates += "20${token}00".toInt()
            PURE_VERSION.matches(token) -> appendVersion(acc.version, token)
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
        }
    }

    private fun appendVersion(into: MutableList<Int>, text: String) {
        text.split('.').forEach { part -> part.toIntOrNull()?.let(into::add) }
    }

    /** The preferred ID of [family]'s newest version; an ID with a version is newer than one without. The provider's
     *  own dates order the versions when it dates every one of them, each by its first ID to come out: the numbers
     *  alone cannot say that xAI's 4.20 came before its 4.7. */
    private fun newest(family: List<ParsedModel>): ParsedModel {
        val versions = family.filter { it.version.isNotEmpty() }.ifEmpty { family }
            .groupBy { model -> model.version.dropLastWhile { it == 0 } }
            .map { (number, models) -> FamilyVersion(number, models, models.mapNotNull { it.created }.minOrNull()) }
        val byNumber = Comparator<FamilyVersion> { a, b -> compareIntLists(a.number, b.number) }
        val dated = versions.all { it.released != null }
        val order = if (dated) compareBy<FamilyVersion> { it.released }.then(byNumber) else byNumber
        return versions.maxWith(order).models.reduce(::pickPreferred)
    }

    /** Two IDs nothing tells apart keep the provider's own order, the first listed. */
    private fun pickPreferred(current: ParsedModel, candidate: ParsedModel): ParsedModel =
        if (compareWithinVersion(candidate, current) > 0) candidate else current

    private fun compareWithinVersion(a: ParsedModel, b: ParsedModel): Int {
        val unversioned = a.version.isEmpty() && b.version.isEmpty()
        return when {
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
            else -> 0
        }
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
}

private data class ParsedModel(
    val rawId: String,
    val familyKey: String,
    val version: List<Int>,
    val dates: List<Int>,
    val explicitLatest: Boolean,
    val prerelease: Boolean,
    val created: Long?,
)

/** The [models] of one family that share a version [number], and when the first of them came out ([released]). */
private data class FamilyVersion(val number: List<Int>, val models: List<ParsedModel>, val released: Long?)

private val TOKEN_SPLIT = Regex("[-_]+")
private val PURE_VERSION = Regex("^\\d+(?:\\.\\d+)*$")
private val PREFIXED_VERSION = Regex("^([a-z]{1,2})(\\d+(?:\\.\\d+)*)$")

private const val MONTH_PATTERN = "(0[1-9]|1[0-2])"
private const val DAY_PATTERN = "(0[1-9]|[12]\\d|3[01])"

// A date is a whole word of the ID, or a run of them: 20251101, 2512 (YYMM), 0309 (MMDD).
private val FULL_DATE = Regex("20\\d{2}$MONTH_PATTERN$DAY_PATTERN")
private val YEAR_MONTH = Regex("2\\d$MONTH_PATTERN")
private val MONTH_DAY = Regex("$MONTH_PATTERN$DAY_PATTERN")

/** The dates an ID writes across several words, each with the one-word date it is read as. The longer forms come first,
 *  so a year is never left behind by a month and day. */
private val SPLIT_DATES = listOf(
    // 2024-11-20
    Regex("(?<![^-_])(20\\d{2})[-_]$MONTH_PATTERN[-_]$DAY_PATTERN(?![^-_])") to "$1$2$3",
    // 08-2024
    Regex("(?<![^-_])$MONTH_PATTERN[-_]20(2\\d)(?![^-_])") to "$2$1",
    // 02-15
    Regex("(?<![^-_])$MONTH_PATTERN[-_]$DAY_PATTERN(?![^-_])") to "$1$2",
)
private const val LATEST_TAG = "latest"
private val PRERELEASE_TAGS = setOf("preview", "beta", "alpha", "exp", "experimental")
