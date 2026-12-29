package splice.core.config

import splice.core.perf.HistoryWindowWords
import splice.core.perf.PerfExportValidation
import splice.core.wire.NETWORK_PORT_MAX

/** Input validation is distinct from effective normalization: PATCH persists what the user asked for. */
internal interface KnobRule {
    val kind: KnobKind
    fun parse(text: String): Any?

    fun effective(
        knob: Knob,
        layer: Map<String, Any?>,
        source: KnobSource,
        testIdleFloor: Boolean,
    ): KnobSetting
}

internal enum class FlagRule : KnobRule {
    SWITCH,
    PINNED_OFF,
    ;

    override val kind: KnobKind get() = KnobKind.BOOL
    override fun parse(text: String): Boolean? = if (this == PINNED_OFF) false else BoolKnobWords.of(text)

    override fun effective(
        knob: Knob,
        layer: Map<String, Any?>,
        source: KnobSource,
        testIdleFloor: Boolean,
    ): KnobSetting.Flag = KnobSetting.Flag(checkNotNull(layer[knob.key] as? Boolean), source)
}

internal enum class CountRule(val min: Long? = null, val max: Long? = null) : KnobRule {
    NUMBER,
    NON_NEGATIVE(min = 0L),
    POSITIVE(min = 1L),
    POSITIVE_INT(min = 1L, max = Int.MAX_VALUE.toLong()),
    NON_NEGATIVE_INT(min = 0L, max = Int.MAX_VALUE.toLong()),
    PORT(min = 1L, max = NETWORK_PORT_MAX.toLong()),
    PERCENT(min = 0L, max = 100L),
    ADMISSION(min = 0L, max = Int.MAX_VALUE.toLong()),
    STRICT_COUNT(min = 0L),
    OPTIONAL_POSITIVE(min = 1L),
    SECOND(min = 1_000L),
    AUTH_CACHE(min = 5_000L),
    FIRST_BYTE(min = 10_000L),
    THIRTY_SECONDS(min = 30_000L),
    STREAM_IDLE(min = 30_000L),

    // The backend ends every socket at 60 minutes; retire it one minute before that.
    SOCKET_AGE(min = 1_000L, max = 3_540_000L),
    ;

    override val kind: KnobKind get() = KnobKind.NUMBER

    override fun parse(text: String): Long? = when {
        this == STRICT_COUNT -> text.toLongOrNull()?.takeIf { it >= checkNotNull(min) }
        this == ADMISSION && text.lowercase() in UNLIMITED -> 0L
        // A double holds whole numbers exactly only up to 2^53, so a whole number is read as one first.
        else -> text.toLongOrNull() ?: text.lowercase().toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
    }

    fun minimum(testIdleFloor: Boolean): Long? = if (this == STREAM_IDLE && testIdleFloor) TEST_IDLE_MS else min

    /** Nonpositive ports restore the default, not port 1. Nonpositive window overrides mean unset. */
    override fun effective(
        knob: Knob,
        layer: Map<String, Any?>,
        source: KnobSource,
        testIdleFloor: Boolean,
    ): KnobSetting.Count {
        val raw = layer[knob.key] as? Long
        val value = when {
            raw == null -> null
            this == PORT && raw <= 0L -> knob.count()
            this == OPTIONAL_POSITIVE && raw <= 0L -> null
            else -> raw.coerceIn(minimum(testIdleFloor), max)
        }
        return KnobSetting.Count(value, source)
    }
}

internal enum class TextRule(val words: List<String>? = null) : KnobRule {
    TEXT,
    BASE_URL {
        override fun normalized(text: String): String = text.trimEnd('/')
    },

    // Empty is the default of both folder lists: no folder beyond the ones splice reads anyway.
    GIT_ROOTS {
        override fun parse(text: String): String = text
    },
    PROJECT_FOLDERS {
        override fun parse(text: String): String? =
            text.takeIf { it.isEmpty() || it.split(':').all(UserHome::rooted) }
    },
    HISTORY_WINDOW {
        override fun parse(text: String): String? = HistoryWindowWords.of(text)?.text
    },
    TOOL_SURFACE {
        override fun normalized(text: String): String = if (text.equals("off", ignoreCase = true)) "off" else "auto"
    },
    QUOTA(KnobWords.QUOTA_POLL),
    SESSION_WAKE(KnobWords.SESSION_WAKE),
    REASONING(KnobWords.SHOW_REASONING),
    BUDGET(KnobWords.BUDGET_ACTIONS),
    EFFORT(KnobWords.EFFORT),
    SUMMARY(KnobWords.SUMMARY),
    VERBOSITY(KnobWords.VERBOSITY),
    ENDPOINT {
        override fun parse(text: String): String? = text.takeIf(PerfExportValidation::endpoint)
    },
    PROTOCOL(listOf("http/protobuf", "grpc")) {
        override fun parse(text: String): String? = text.takeIf(PerfExportValidation::protocol)
    },
    HEADERS {
        override fun parse(text: String): String? = text.takeIf { PerfExportValidation.parseHeaders(it) != null }
    },
    SIGNALS {
        override fun parse(text: String): String? = text.takeIf { PerfExportValidation.parseSignals(it) != null }
    },
    ;

    override val kind: KnobKind get() = KnobKind.STRING

    // An empty endpoint or signal list deliberately disables export, and an empty folder list names none.
    // Ordinary text cannot be blank.
    override fun parse(text: String): String? =
        if (words == null) text.ifEmpty { null } else text.lowercase().takeIf { it in words }

    protected open fun normalized(text: String): String = text

    override fun effective(
        knob: Knob,
        layer: Map<String, Any?>,
        source: KnobSource,
        testIdleFloor: Boolean,
    ): KnobSetting.Text {
        val text = layer[knob.key] as? String
        return KnobSetting.Text(text?.let(::normalized), source)
    }
}

// why: test streams must be able to exercise the idle probe at the watchdog's quarter-second cadence.
private const val TEST_IDLE_MS = 250L
private val UNLIMITED = setOf("", "unlimited", "off", "none")
