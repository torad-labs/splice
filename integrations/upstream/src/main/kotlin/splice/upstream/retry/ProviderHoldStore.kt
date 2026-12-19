// NEW: V4-412. What a provider said about when it stops refusing survives a restart. Two statements
// only, both WALL instants because a restart resets the elapsed clock they were measured on: the
// provider's reset (V4-47's capture, read by status and usage) and the plan window it named spent
// (V4-233). The fail-fast horizon is NOT here: it is splice's own follower protection, clamped at
// 120s, and restart stays its escape hatch (RateLimitCooldown's header, V4-47).
package splice.upstream.retry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.usage.PlanLimit
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.wire.NativeReply
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path

/** The provider's word, as wall instants in epoch seconds; any part may be absent. [plan] holds the whole login and
 *  each of [models] one model's week (PlanLimit.oneModel, Nov 3, 2026). [read] is splice's own beside it: the usage
 *  figure each held window last read, by the window's name, which a later reading has to fall from to end the hold
 *  before its time (PlanHold.weigh, Nov 13, 2026). */
public data class ProviderHold(
    val providerResetAtEpochSeconds: Long?,
    val plan: PlanLimit?,
    val models: List<PlanLimit> = emptyList(),
    val read: Map<String, Double> = emptyMap(),
) {
    public var rateLimitReply: NativeReply? = null
        internal set
    val isEmpty: Boolean get() = providerResetAtEpochSeconds == null && plan == null && models.isEmpty()

    /** True once every still-active hold component of this [ProviderHold] is durably reflected in [target]. */
    public fun isPersistedIn(
        target: ProviderHold?,
        expectedReply: NativeReply?,
        nowSeconds: Long,
    ): Boolean {
        if (!resetPersisted(target, nowSeconds)) return false
        if (!replyPersisted(target, expectedReply, nowSeconds)) return false
        return planPersisted(target?.plan, nowSeconds) &&
            modelsPersisted(target?.models.orEmpty(), nowSeconds)
    }

    private fun resetPersisted(target: ProviderHold?, nowSeconds: Long): Boolean {
        val wanted = providerResetAtEpochSeconds?.takeIf { it > nowSeconds } ?: return true
        return (target?.providerResetAtEpochSeconds ?: 0L) >= wanted
    }

    private fun replyPersisted(
        target: ProviderHold?,
        expectedReply: NativeReply?,
        nowSeconds: Long,
    ): Boolean {
        if (rateLimitReply == null) return true
        val activeReset = providerResetAtEpochSeconds?.let { it > nowSeconds } == true
        val activePlan = plan?.let { !it.modelUnknown && it.resetEpochSeconds > nowSeconds } == true
        return (!activeReset && !activePlan) || target?.rateLimitReply == expectedReply
    }

    private fun planPersisted(target: PlanLimit?, nowSeconds: Long): Boolean {
        val wanted = plan?.takeIf { !it.modelUnknown && it.resetEpochSeconds > nowSeconds } ?: return true
        return (target?.resetEpochSeconds ?: 0L) >= wanted.resetEpochSeconds
    }

    private fun modelsPersisted(target: List<PlanLimit>, nowSeconds: Long): Boolean = models
        .filter { it.forOneModel && it.resetEpochSeconds > nowSeconds }
        .all { wanted -> target.any { it.model == wanted.model && it.resetEpochSeconds >= wanted.resetEpochSeconds } }
}

/** Where a head's or pool account's [ProviderHold] lives between restarts. */
public interface ProviderHoldStore {
    /** The stored statement, or null when none is stored or it cannot be read. */
    public fun load(): ProviderHold?

    /** Replaces the stored statement; an empty one removes it. */
    public fun save(hold: ProviderHold)

    /** Isolates a proved credential. A store without a scoped implementation persists nothing for it. */
    public fun forCredential(key: String): ProviderHoldStore? = null

    /** Enumerates persisted credential identities for reporting before any caller arrives. */
    public fun credentialKeys(): List<String> = emptyList()

    /** Where the hold a refusal put on this login itself is kept, beside the provider's word on its limits; none
     *  where the store keeps none, and that hold then lasts until a restart. */
    public fun loginHold(): LoginHoldStore? = null
}

/** [word] with the login's own hold kept in [login], whichever credential the store is scoped to. The provider's
 *  word is kept per credential, and a login whose token is renewed is still the same login: its hold has to be found
 *  under the token a restart finds, so it stays in the one place its owner names. */
public class ProviderHoldWithLogin(
    private val word: ProviderHoldStore,
    private val login: LoginHoldStore,
) : ProviderHoldStore by word {
    override fun forCredential(key: String): ProviderHoldStore? =
        word.forCredential(key)?.let { ProviderHoldWithLogin(it, login) }

    override fun loginHold(): LoginHoldStore = login
}

/** [ProviderHoldStore] over one small JSON file, 0600 like every state file, written atomically.
 *  A missing file is the normal first boot and says nothing; a file that cannot be read or parsed
 *  loads as none and logs the failure class, never the credential-keyed filename or file content. */
public class FileProviderHoldStore(
    private val path: Path,
    private val log: LogSink,
) : ProviderHoldStore {

    override fun forCredential(key: String): FileProviderHoldStore {
        require(credentialKey(key))
        val scoped = path.resolveSibling("${path.fileName.toString().removeSuffix(".json")}-$key.json")
        return FileProviderHoldStore(scoped, log)
    }

    /** A sibling file. Its name ends in a word no credential key is, so [credentialKeys] never lists it. */
    override fun loginHold(): LoginHoldStore =
        FileLoginHoldStore(path.resolveSibling("${path.fileName.toString().removeSuffix(".json")}-login.json"), log)

    private fun credentialKey(key: String): Boolean =
        key.length == CREDENTIAL_KEY_HEX_CHARS && key.all { it in '0'..'9' || it in 'a'..'f' }

    override fun credentialKeys(): List<String> {
        val directory = path.toAbsolutePath().parent
        if (!Files.isDirectory(directory)) return emptyList()
        val prefix = "${path.fileName.toString().removeSuffix(".json")}-"
        return Cancellables.runCatchingCancellable {
            Files.list(directory).use { entries ->
                entries.map { it.fileName.toString() }
                    .filter { it.startsWith(prefix) && it.endsWith(".json") }
                    .map { it.removePrefix(prefix).removeSuffix(".json") }
                    .filter(::credentialKey)
                    .toList()
            }
        }.onFailure {
            log(
                "[provider-hold] hold census failed (${it::class.simpleName}); callers restore their own\n",
            )
        }.getOrDefault(emptyList())
    }

    override fun load(): ProviderHold? {
        if (!Files.exists(path)) return null
        return Cancellables.runCatchingCancellable {
            val root = Json.parseToJsonElement(Files.readString(path)).jsonObject
            val models = (root[MODEL_WEEKS] as? JsonArray).orEmpty().mapNotNull { plan(it as? JsonObject) }
            val read = (root[READ] as? JsonObject).orEmpty()
                .mapNotNull { (window, percent) -> JsonScalars.str(percent)?.toDoubleOrNull()?.let { window to it } }
                .toMap()
            ProviderHold(JsonScalars.long(root, RESET_AT), plan(root[PLAN] as? JsonObject), models, read).also { hold ->
                root[REPLY]?.let { hold.rateLimitReply = Json.decodeFromJsonElement(NativeReply.serializer(), it) }
            }
        }.onFailure {
            log("[provider-hold] ignoring unreadable hold (${it::class.simpleName}); the provider will say again\n")
        }.getOrNull()
    }

    override fun save(hold: ProviderHold) {
        Cancellables.runCatchingCancellable {
            if (hold.isEmpty) {
                Files.deleteIfExists(path)
            } else {
                SecureFile.writeAtomic0600(path, json(hold))
            }
        }.onFailure {
            log("[provider-hold] could not write hold (${it::class.simpleName}); the hold lasts until restart\n")
        }
    }

    private fun plan(obj: JsonObject?): PlanLimit? {
        val claim = JsonScalars.str(obj, CLAIM) ?: return null
        return JsonScalars.long(obj, RESET_AT)?.let { PlanLimit(claim, it, model = JsonScalars.str(obj, WEEK_MODEL)) }
    }

    private fun json(hold: ProviderHold): String = JsonWire.string(
        buildJsonObject {
            hold.providerResetAtEpochSeconds?.let { put(RESET_AT, it) }
            hold.rateLimitReply?.let { put(REPLY, Json.encodeToJsonElement(NativeReply.serializer(), it)) }
            hold.plan?.let { limit -> putJsonObject(PLAN) { planFields(this, limit) } }
            if (hold.models.isNotEmpty()) {
                putJsonArray(MODEL_WEEKS) { hold.models.forEach { limit -> addJsonObject { planFields(this, limit) } } }
            }
            if (hold.read.isNotEmpty()) {
                putJsonObject(READ) { hold.read.forEach { (window, percent) -> put(window, percent) } }
            }
        },
    )

    /** One plan window's fields, the same in [PLAN] and in each of [MODEL_WEEKS]. */
    private fun planFields(into: JsonObjectBuilder, limit: PlanLimit) {
        into.put(CLAIM, limit.claim)
        into.put(RESET_AT, limit.resetEpochSeconds)
        limit.model?.let { into.put(WEEK_MODEL, it) }
    }
}

private const val RESET_AT = "reset_at_epoch_seconds"
private const val PLAN = "plan"
private const val CLAIM = "claim"
private const val MODEL_WEEKS = "models"
private const val WEEK_MODEL = "model"
private const val REPLY = "rate_limit_reply"
private const val READ = "read_percent"

// why: SHA-256 has 32 digest bytes and two hexadecimal characters per byte.
private const val CREDENTIAL_KEY_HEX_CHARS = 64

/** One atomic hold mutation, under the same owner as a posting receipt's acceptance. */
internal fun interface HoldChange {
    operator fun invoke()
}

/** The two halves of one [ProviderHold], held together so either can change and the file always
 *  carries both. [RateLimitCooldown] writes the provider's reset and [PlanHold] the plan window;
 *  neither knows the other or the file. With no store it only remembers, as before V4-412. */
internal class ProviderHolds(private val store: ProviderHoldStore?) {
    private var resetAt: Long? = null
    private var plan: PlanLimit? = null
    private var models: List<PlanLimit> = emptyList()
    private var read: Map<String, Double> = emptyMap()
    private var reply: NativeReply? = null
    private var generation = 0L

    /** Posting and acceptance share the refusal writers' monitor, never a clock comparison. */
    @Synchronized
    fun posted(): Long = generation

    @Synchronized
    fun accepted(posted: Long, clear: HoldChange) {
        if (posted == generation) clear()
    }

    @Synchronized
    fun refusing(write: HoldChange) {
        generation++
        write()
    }

    var rateLimitReply: NativeReply?
        @Synchronized
        get() = reply

        @Synchronized
        set(value) {
            if (value != null) generation++
            // Equal refusals still advance evidence, but unchanged state needs no disk write.
            // Successful turns must not rewrite a retained model week while holding this lock.
            if (reply == value) return
            reply = value
            store?.save(snapshot())
        }

    private fun snapshot(): ProviderHold = ProviderHold(
        resetAt,
        plan,
        models,
        read,
    ).also { it.rateLimitReply = rateLimitReply }

    /** What was stored, read once at construction; consumers keep only what has not passed. */
    fun stored(): ProviderHold = store?.load() ?: ProviderHold(null, null)

    /** Records the provider's reset (null when it ended) beside the plan window and writes both. */
    @Synchronized
    fun providerReset(epochSeconds: Long?) {
        if (epochSeconds != null) generation++
        if (resetAt == epochSeconds) return
        resetAt = epochSeconds
        store?.save(snapshot())
    }

    /** Records the plan windows, the whole login's [whole] (null when none is held) and each model's week in [weeks],
     *  beside the provider's reset, and writes them all. A new refusal is counted by [refusing], which the hold runs
     *  this inside: an answer that ends one model's week leaves another's standing and must not read as a refusal.
     *  [figures] is what each of those windows last read (ProviderHold.read). */
    @Synchronized
    fun plans(whole: PlanLimit?, weeks: List<PlanLimit>, figures: Map<String, Double>) {
        // The same windows with the same figures are already in the file.
        if (listOf(plan, models, read) == listOf(whole, weeks, figures)) return
        plan = whole
        models = weeks
        read = figures
        store?.save(snapshot())
    }

    /** Seeds what a restart [kept] of what was [stored]; a statement that has passed is dropped from
     *  the file too, so it is not read again. */
    @Synchronized
    fun restored(stored: ProviderHold, kept: ProviderHold) {
        resetAt = kept.providerResetAtEpochSeconds
        plan = kept.plan
        models = kept.models
        read = kept.read
        reply = stored.rateLimitReply.takeUnless { kept.isEmpty }
        if (kept != stored || reply != stored.rateLimitReply) store?.save(snapshot())
    }
}
