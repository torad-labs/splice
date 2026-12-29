// NEW: DR-65 (codex security probe 2026-08-31) — one renderer for any failure whose exception
// text may quote the bytes of the file that produced it. kotlinx parse exceptions embed a
// "JSON input:" excerpt of the parsed input, so a bare `$failure` on a credential or state
// file's parse cause copied token/env bytes into daemon.log and /mgmt introspection.
package splice.core.util

import java.io.EOFException
import java.io.InterruptedIOException
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.FileSystemLoopException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.NotLinkException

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

    /** Filesystem and network failures keep the useful facts: the JDK class that names them, with the path, host or
     *  system error their message carries. Every other exception renders as a FIXED literal: a parser's message can
     *  quote the input it failed on. An end-of-file is a parser's failure as often as a socket's, so it keeps its name
     *  alone.
     *
     *  The name comes from the branch, never from toString(): a subclass overrides it and says what it likes (codex
     *  probe, 2026-08-31), and reflection is walled. So a subclass renders under the JDK class it extends. Keep every
     *  read of a message in this function: it is the wall's sink, named by file and function in
     *  SafeFailureRenderLawTest. */
    public fun render(failure: Throwable): String = when (failure) {
        is TopologySlotsFailure -> failure.problem.detail
        is TopologyStructureFailure, is TopologyRefusal -> failure.message.orEmpty()
        is FileSystemException -> named(fileFailure(failure), failure.message)
        is EOFException -> "java.io.EOFException"
        else -> networkFailure(failure)?.let { named(it, failure.message?.takeIf(PLAIN_WORDS::matches)) }
            ?: "failure (message withheld: it may quote file bytes)"
    }

    private fun named(name: String, words: String?): String = if (words == null) name else "$name: $words"

    private fun fileFailure(failure: FileSystemException): String = when (failure) {
        is NoSuchFileException -> "java.nio.file.NoSuchFileException"
        is AccessDeniedException -> "java.nio.file.AccessDeniedException"
        is FileAlreadyExistsException -> "java.nio.file.FileAlreadyExistsException"
        is DirectoryNotEmptyException -> "java.nio.file.DirectoryNotEmptyException"
        is NotDirectoryException -> "java.nio.file.NotDirectoryException"
        is AtomicMoveNotSupportedException -> "java.nio.file.AtomicMoveNotSupportedException"
        else -> linkFailure(failure)
    }

    private fun linkFailure(failure: FileSystemException): String = when (failure) {
        is FileSystemLoopException -> "java.nio.file.FileSystemLoopException"
        is NotLinkException -> "java.nio.file.NotLinkException"
        else -> "java.nio.file.FileSystemException"
    }

    private fun networkFailure(failure: Throwable): String? = when (failure) {
        is SocketException -> socketFailure(failure)
        is UnknownHostException -> "java.net.UnknownHostException"
        is SocketTimeoutException -> "java.net.SocketTimeoutException"
        is InterruptedIOException -> "java.io.InterruptedIOException"
        else -> null
    }

    private fun socketFailure(failure: SocketException): String = when (failure) {
        is ConnectException -> "java.net.ConnectException"
        is NoRouteToHostException -> "java.net.NoRouteToHostException"
        is BindException -> "java.net.BindException"
        is PortUnreachableException -> "java.net.PortUnreachableException"
        else -> "java.net.SocketException"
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

// why: a system error, a host or an address is words in any language and these marks. A quoted document, a key=value
// line or a URL's query is not: ktor's timeouts extend the JDK's and quote the whole request URL.
private val PLAIN_WORDS = Regex("""[\p{L}\p{M}\p{N} .,:;()\[\]/_%+'’-]+""")
private const val SPLICE_PACKAGE = "splice."
private val KOTLIN_SOURCE = Regex("[A-Za-z0-9_]+\\.kt")
private val SOURCE_FILE = Regex("[A-Za-z0-9_]+\\.(?:kt|java)")
