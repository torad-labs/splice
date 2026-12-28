// NEW: DR-65 (codex security probe 2026-08-31) — one renderer for any failure whose exception
// text may quote the bytes of the file that produced it. kotlinx parse exceptions embed a
// "JSON input:" excerpt of the parsed input, so a bare `$failure` on a credential or state
// file's parse cause copied token/env bytes into daemon.log and /mgmt introspection.
package splice.core.util

/** A fixed tier-declaration diagnosis. No source values or parser text enter its message. */
public class TopologySlotsFailure(public val problem: Problem) : IllegalArgumentException(problem.detail) {
    public enum class Problem(public val detail: String) {
        UNKNOWN("model_slots contains an unknown Claude tier; use opus, sonnet, haiku or fable"),
        DUPLICATE("model_slots contains duplicate tiers; keep one assignment per tier"),
        BLANK_ID("model_slots model ids must not be blank"),
        COMPETING(
            "models entries with slots and model_slots compete; keep slots in models or keep model_slots, not both",
        ),
    }
}

/** A structural finding about splice.toml (a table defined twice, a models line repeated), named by its table header
 *  alone. The header comes from the masked text, where strings and comments are blanked, so it quotes no value. */
public class TopologyStructureFailure(detail: String) : IllegalArgumentException(detail)

/** Every reason splice.toml cannot serve, listed at once: boot refuses on the whole list, not on the first of it. Each
 *  finding names a key path and a line and never a value, so the message is safe to print and to log whole. A list
 *  with a finding from splice's environment or its saved settings is named as splice's settings, not as the file. */
public class TopologyRefusal(public val findings: List<splice.core.topology.TopologyFinding>) :
    IllegalArgumentException(
        (if (findings.all { it.inFile }) "splice.toml has" else "splice's settings have") +
            " ${findings.size} problem(s); splice cannot start on this file. Run `splice check-config --fix`:" +
            findings.joinToString("") { "\n  - ${it.text()}" },
    ) {
    init {
        require(findings.isNotEmpty())
    }
}

public object SafeFailureText {

    /** Filesystem and network failures keep their full text — their messages are paths, hosts
     *  and timeouts, the useful safe diagnostics. Every other exception renders as a FIXED
     *  literal: parser messages can quote the input they failed on, and the class name is only
     *  reachable through overridable toString() (reflection is walled), so a throwable that
     *  overrides toString() colon-free would ride any prefix-taking render into diagnostics
     *  verbatim (codex probe, 2026-08-31). No virtual call happens outside the allowlist. */
    public fun render(failure: Throwable): String = when (failure) {
        is TopologySlotsFailure -> failure.problem.detail
        is TopologyStructureFailure -> failure.message.orEmpty()
        is TopologyRefusal -> failure.message.orEmpty()
        // These exact filesystem/network classes carry paths, hosts or timeouts, never parsed file values.
        // This function is the wall's sink, named by file and function in SafeFailureRenderLawTest.
        is java.nio.file.FileSystemException,
        is java.net.SocketException,
        is java.net.UnknownHostException,
        is java.io.InterruptedIOException,
        is java.io.EOFException,
        -> failure.toString()
        else -> "failure (message withheld: it may quote file bytes)"
    }

    /** The first line of the text a decoder gave for an input its CALLER masked before decoding, every secret in
     *  it replaced by the mask. Such a text can quote only the operator's own request and the mask, never a stored
     *  secret or file bytes, so it is the one throwable text this object hands out whole. A caller that has not
     *  masked its input uses [render]. */
    public fun maskedInputRefusal(failure: Throwable): String {
        return failure.message.orEmpty().lineSequence().first()
    }

    /** Where [failure] was thrown, as ` at File.kt:LINE` for the first frame in splice's own code. A
     *  code location never quotes content, so an invariant that fires on a live turn is locatable from
     *  daemon.log while its message stays withheld. Only a splice-package frame with a plain Kotlin
     *  source name counts; anything else, or a stackless throwable, renders as nothing. */
    public fun site(failure: Throwable): String {
        val frame = failure.stackTrace.firstOrNull { it.className.startsWith(SPLICE_PACKAGE) } ?: return ""
        val file = frame.fileName?.takeIf(KOTLIN_SOURCE::matches) ?: return ""
        return " at $file:${frame.lineNumber}"
    }

    /** Where [failure] was thrown, as ` at File.kt:LINE` for the first frame with a plain Kotlin or Java source name
     *  (including external mode JARs outside `splice.`). Never quotes exception text or file bytes. */
    public fun anySite(failure: Throwable): String {
        val frame = failure.stackTrace.firstOrNull {
            it.fileName?.let(SOURCE_FILE::matches) == true && it.lineNumber > 0
        } ?: return ""
        return " at ${frame.fileName}:${frame.lineNumber}"
    }
}

private const val SPLICE_PACKAGE = "splice."
private val KOTLIN_SOURCE = Regex("[A-Za-z0-9_]+\\.kt")
private val SOURCE_FILE = Regex("[A-Za-z0-9_]+\\.(?:kt|java)")
