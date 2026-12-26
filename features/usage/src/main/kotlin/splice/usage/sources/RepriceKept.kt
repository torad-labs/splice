// NEW: Oct 20, 2026 — the hours EconomicsReprice has settled, kept across a restart while the cards they were priced at
// are still the ones in force.
//
// why: its answers lived only in memory, and every hour recorded before the plan split asks to be priced again, so each
// start decoded every archived perf generation back to the oldest of them: about 57% of the allocation in the first
// 40 s of a boot on Oct 20, 12 s of claudex's start and 20 s of claude-splice's. A price is only as good as
// the cards behind it, so the kept answers carry a key over the build, the card of every model their hours ran and the
// plan answer for every account that carried them, and are all dropped when that key differs.
package splice.usage.sources

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import splice.core.json.SpliceJson
import splice.core.model.TurnPrice
import splice.core.util.HandledFailures
import splice.head.usage.AccountOnPlan
import splice.head.usage.BucketCost
import splice.storage.io.SecureFile
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarFile

// The classes a repriced hour's figures come from: the cards and bills, the perf row shapes, the bucket arithmetic and
// this package's rebuild of an hour from its rows. A change to any of them prices every kept hour again.
private val PRICING_CLASSES = listOf(
    "splice/core/model/",
    "splice/core/perf/",
    "splice/head/usage/",
    "splice/usage/perf/",
    "splice/usage/sources/Economics",
    "splice/usage/sources/Reprice",
)

/** One settled hour: the rollup figures it answered, and its repriced cost (null when its rows are not its turns). */
internal data class RepriceSettled(public val recorded: List<Long>, public val cost: BucketCost?)

/** What a previous run kept, when its key still holds: the hours, and the models and accounts they ran on. */
internal data class RepriceKeptHours(
    public val settled: Map<Long, RepriceSettled>,
    public val models: Set<String>,
    public val accounts: Set<String?>,
)

/** A repriced cost as it is kept on disk. */
@Serializable
internal data class SavedRepriceCost(
    public val costUsd: Double? = null,
    public val unpricedTurns: Long = 0,
    public val failedTurns: Long? = null,
    public val planTurns: Long? = null,
    public val planValueUsd: Double? = null,
    public val planUnpricedTurns: Long? = null,
) {
    public fun cost(): BucketCost = BucketCost(
        costUsd,
        unpricedTurns,
        failedTurns,
        planTurns,
        planValueUsd,
        planUnpricedTurns,
    )
}

/** One settled hour as it is kept on disk; no cost is the answer that its rows are not its turns. */
@Serializable
internal data class SavedRepriceHour(
    public val hour: Long,
    public val recorded: List<Long>,
    public val cost: SavedRepriceCost? = null,
)

/** Every kept hour, the models and accounts they ran on, and the key their prices were made under. */
@Serializable
internal data class SavedReprice(
    public val key: String,
    public val models: List<String>,
    public val accounts: List<String?>,
    public val hours: List<SavedRepriceHour>,
)

/** The build this daemon runs, as far as a price depends on it. For a jar, a digest of the classes that turn request
 *  rows into a priced hour ([PRICING_CLASSES]), so an install that changes none of them keeps its prices: keying on the
 *  jar file's own identity, size and time dropped them at every install (four on Oct 22), and each boot after one
 *  repriced about 1 GB of request records for claudex and 1.35 GB for claude-splice, 14 s and 21 s of their starts. A
 *  class directory, as tests run, keeps each entry's identity, size and time.
 *
 *  Made once for the process (#525, Nov 13, 2026): what a daemon runs does not change under it. Every command asked
 *  for its own while it was assembled, and making one walks every entry of the jar, 49,000 in a release, and digests
 *  3 MB of classes: 30 to 110 ms measured alone, thirteen times at each start, on the thread that builds the commands
 *  one after another while their requests wait. The start makes it while it waits for the daemon lock
 *  (DaemonBoundary.beginAheadOfLock). */
public object RunningBuild {
    private val made by lazy {
        System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
            .filter(String::isNotEmpty)
            .joinToString("|") { entry -> "$entry:${of(Path.of(entry))}" }
    }

    public fun id(): String = made

    /** What the class path entry at [path] says of the build: a digest for a jar, the entry's own facts otherwise. */
    internal fun of(path: Path): String =
        path.takeIf { it.fileName?.toString()?.endsWith(".jar") == true }?.let(::pricing) ?: mark(path)

    /** The digest of the pricing classes in the jar at [path], names and bytes in name order; null when unreadable. */
    private fun pricing(path: Path): String? = try {
        JarFile(path.toFile()).use(::digest)
    } catch (failure: IOException) {
        HandledFailures.record("running_build.jar_digest", failure)
        null
    }

    private fun digest(jar: JarFile): String {
        val digest = MessageDigest.getInstance("SHA-256")
        jar.entries().asSequence()
            .filter { entry -> entry.name.endsWith(".class") && PRICING_CLASSES.any(entry.name::startsWith) }
            .sortedBy { it.name }
            .forEach { entry ->
                digest.update(entry.name.toByteArray(StandardCharsets.UTF_8))
                jar.getInputStream(entry).use { digest.update(it.readBytes()) }
            }
        return "pricing:" + digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun mark(path: Path): String = try {
        val key = Files.getAttribute(path, "fileKey", LinkOption.NOFOLLOW_LINKS)
        "$key:${Files.size(path)}:${Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis()}"
    } catch (failure: IOException) {
        HandledFailures.record("running_build.path_mark", failure)
        "unreadable"
    }
}

/** The key a price is good under: the build, and the card and plan answer in force for the models and accounts. */
internal class RepriceCards(
    private val price: TurnPrice,
    private val plans: AccountOnPlan,
    private val build: String = RunningBuild.id(),
) {
    public fun key(models: Set<String>, accounts: Set<String?>): String {
        val text = buildString {
            append(build).append('\n')
            models.sorted().forEach { append(it).append('=').append(price.cardOf(it)).append('\n') }
            accounts.sortedBy { it.orEmpty() }.forEach { append(it).append('=').append(plans(it)).append('\n') }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/** Where one head's settled repricing is kept: `<head>-perf-reprice.json`, beside the live request log. */
internal class RepriceKept(files: PerfReadFiles, private val cards: RepriceCards) {
    private val path = files.stateFile("reprice")
    private val json = SpliceJson.ignoreUnknown

    /** The kept hours when the key they were priced under is the key now; otherwise none, so every hour is priced
     *  again. */
    public fun load(): RepriceKeptHours? {
        val kept = decoded() ?: return null
        val models = kept.models.toSet()
        val accounts = kept.accounts.toSet()
        if (cards.key(models, accounts) != kept.key) return null
        val settled = kept.hours.associate { it.hour to RepriceSettled(it.recorded, it.cost?.cost()) }
        return RepriceKeptHours(settled, models, accounts)
    }

    /** Best effort: hours that cannot be kept are priced again after the next restart, as before. */
    public fun save(kept: RepriceKeptHours) {
        try {
            val hours = kept.settled.entries.sortedBy { it.key }.map { (hour, answer) ->
                SavedRepriceHour(hour, answer.recorded, answer.cost?.let(::saved))
            }
            val saved = SavedReprice(
                key = cards.key(kept.models, kept.accounts),
                models = kept.models.sorted(),
                accounts = kept.accounts.sortedBy { it.orEmpty() },
                hours = hours,
            )
            SecureFile.writeAtomic0600(path, json.encodeToString(SavedReprice.serializer(), saved))
        } catch (failure: IOException) {
            // The hours still stand in memory for this run.
            HandledFailures.record("reprice_kept.save", failure)
        }
    }

    private fun decoded(): SavedReprice? {
        if (!Files.exists(path)) return null
        return try {
            json.decodeFromString(SavedReprice.serializer(), Files.readString(path))
        } catch (failure: IOException) {
            HandledFailures.record("reprice_kept.load_io", failure)
            null
        } catch (failure: SerializationException) {
            HandledFailures.record("reprice_kept.load_serialization", failure)
            null
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("reprice_kept.load_invalid", failure)
            null
        }
    }

    private fun saved(cost: BucketCost): SavedRepriceCost = SavedRepriceCost(
        costUsd = cost.costUsd,
        unpricedTurns = cost.unpricedTurns,
        failedTurns = cost.failedTurns,
        planTurns = cost.planTurns,
        planValueUsd = cost.planValueUsd,
        planUnpricedTurns = cost.planUnpricedTurns,
    )
}
