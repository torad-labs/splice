// NEW: argument parser for `splice launch claude`.
package splice.sessions.command.launch

import splice.daemonclient.command.END_OF_FLAGS
import splice.sessions.peerhost.SEATD_JSON_FLAG

internal data class SeatFlags(
    val name: String? = null,
    val workDir: String? = null,
    val detach: Boolean = false,
    val brief: String? = null,
    val json: Boolean = false,
    val direct: Boolean = false,
) {
    fun requiresSeatd(): Boolean = name != null || detach || brief != null || json
}

internal data class ClaudeLaunchOptions(
    val seat: SeatFlags = SeatFlags(),
    val model: String? = null,
    val profile: String? = null,
    val extraArgs: List<String> = emptyList(),
    val failIfExhausted: Boolean = false,
)

internal sealed class LaunchParseResult {
    data class Parsed(val options: ClaudeLaunchOptions) : LaunchParseResult()

    data class Invalid(val message: String) : LaunchParseResult()
}

/** Parses Splice's own launch flags before `--` and forwards everything else verbatim to Claude Code. */
internal class LaunchArgsParser {

    fun parse(args: List<String>): LaunchParseResult {
        val state = ParseState()
        var index = 0
        while (index < args.size) {
            val token = args[index]
            if (token == END_OF_FLAGS) {
                state.extraArgs.addAll(args.subList(index + 1, args.size))
                break
            }
            val next = consume(args, index, state) ?: return LaunchParseResult.Invalid(state.error.orEmpty())
            index += next
        }
        return validate(state.toOptions())
    }

    private fun consume(args: List<String>, index: Int, state: ParseState): Int? {
        val token = args[index]
        return when {
            token == FLAG_DETACH -> takeSwitch(state.detach, FLAG_DETACH, state) { state.detach = true }
            token == SEATD_JSON_FLAG -> takeSwitch(state.json, SEATD_JSON_FLAG, state) { state.json = true }
            token == FLAG_DIRECT -> takeSwitch(state.direct, FLAG_DIRECT, state) { state.direct = true }
            token == FLAG_FAIL_IF_EXHAUSTED ->
                takeSwitch(state.failIfExhausted, FLAG_FAIL_IF_EXHAUSTED, state) { state.failIfExhausted = true }
            else -> consumeValuedOrExtra(args, index, state)
        }
    }

    private fun consumeValuedOrExtra(args: List<String>, index: Int, state: ParseState): Int? {
        val token = args[index]
        val pair = matchValued(token, args.getOrNull(index + 1)) ?: run {
            state.extraArgs += token
            return 1
        }
        val (flag, value, step) = pair
        if (value.isNullOrBlank()) {
            state.error = "$flag requires a value"
            return null
        }
        return if (applyValued(flag, value, state)) step else null
    }

    private fun matchValued(token: String, next: String?): Triple<String, String?, Int>? {
        val flag = VALUED_FLAGS.firstOrNull { token == it || token.startsWith("$it=") } ?: return null
        return if (token == flag) {
            Triple(flag, next, 2)
        } else {
            Triple(flag, token.substringAfter('='), 1)
        }
    }

    private fun applyValued(flag: String, value: String, state: ParseState): Boolean = when (flag) {
        FLAG_NAME -> assignOnce(state.name, flag, state) { state.name = value }
        FLAG_CWD, FLAG_WORK_DIR -> assignOnce(state.workDir, FLAG_WORK_DIR, state) { state.workDir = value }
        FLAG_MODEL -> assignOnce(state.model, flag, state) { state.model = value }
        FLAG_PROFILE -> assignOnce(state.profile, flag, state) { state.profile = value }
        FLAG_BRIEF -> assignOnce(state.brief, flag, state) { state.brief = value }
        else -> false
    }

    private inline fun takeSwitch(alreadySet: Boolean, flag: String, state: ParseState, set: () -> Unit): Int? {
        if (alreadySet) {
            state.error = "$flag was given more than once"
            return null
        }
        set()
        return 1
    }

    private inline fun assignOnce(current: String?, flag: String, state: ParseState, set: () -> Unit): Boolean {
        if (current != null) {
            state.error = "$flag was given more than once"
            return false
        }
        set()
        return true
    }

    private fun validate(options: ClaudeLaunchOptions): LaunchParseResult {
        val seat = options.seat
        val error = when {
            seat.name != null && !SEAT_NAME_PATTERN.matches(seat.name) ->
                "invalid seat name '${seat.name}': use letters, digits, '.', '_' or '-'"
            seat.json && !seat.detach -> "$SEATD_JSON_FLAG requires $FLAG_DETACH"
            seat.direct && seat.requiresSeatd() ->
                "$FLAG_DIRECT cannot be combined with $FLAG_NAME, $FLAG_DETACH, $FLAG_BRIEF or $SEATD_JSON_FLAG"
            else -> null
        }
        return if (error != null) LaunchParseResult.Invalid(error) else LaunchParseResult.Parsed(options)
    }

    private class ParseState {
        var name: String? = null
        var workDir: String? = null
        var model: String? = null
        var profile: String? = null
        var detach: Boolean = false
        var brief: String? = null
        var json: Boolean = false
        var direct: Boolean = false
        var failIfExhausted: Boolean = false
        val extraArgs: MutableList<String> = mutableListOf()
        var error: String? = null

        fun toOptions(): ClaudeLaunchOptions = ClaudeLaunchOptions(
            seat = SeatFlags(name, workDir, detach, brief, json, direct),
            model = model,
            profile = profile,
            extraArgs = extraArgs.toList(),
            failIfExhausted = failIfExhausted,
        )
    }
}

private const val FLAG_NAME = "--name"
private const val FLAG_CWD = "--cwd"
private const val FLAG_WORK_DIR = "--work-dir"
private const val FLAG_MODEL = "--model"
private const val FLAG_PROFILE = "--profile"
private const val FLAG_DETACH = "--detach"
private const val FLAG_BRIEF = "--brief"
private const val FLAG_DIRECT = "--direct"
private const val FLAG_FAIL_IF_EXHAUSTED = "--fail-if-exhausted"

private val VALUED_FLAGS = setOf(FLAG_NAME, FLAG_CWD, FLAG_WORK_DIR, FLAG_MODEL, FLAG_PROFILE, FLAG_BRIEF)
private val SEAT_NAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
