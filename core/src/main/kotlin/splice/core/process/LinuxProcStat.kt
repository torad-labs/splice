package splice.core.process

// Absolute field numbers in proc_pid_stat(5).
private const val PROC_STAT_STATE = 3 // why: state follows pid and the parenthesized command.
private const val PROC_STAT_PPID = 4 // why: ppid is the first number after state.
private const val PROC_STAT_PGRP = 5 // why: pgrp immediately follows ppid.
private const val PROC_STAT_TPGID = 8 // why: tpgid follows the session and controlling terminal numbers.
private const val PROC_STAT_START = 22 // why: starttime follows the obsolete timer field.

/**
 * One Linux `/proc/<pid>/stat` record. A command can contain spaces, newlines and closing parentheses.
 * Read only as far as the requested field: process-table walks need just the first few, and a short
 * record can still report a state. Callers decide what missing evidence means.
 */
public class LinuxProcStat(bytes: ByteArray) {
    // The command may contain arbitrary bytes. Preserve each one without requiring valid UTF-8.
    private val raw = String(bytes, Charsets.ISO_8859_1)

    private val stateIndex = locateState()

    public val pid: Long? = raw.substringBefore(' ').toLongOrNull()
    public val state: Char? = raw.getOrNull(stateIndex)
    public val parentPid: Long? get() = number(PROC_STAT_PPID)
    public val processGroup: Long? get() = number(PROC_STAT_PGRP)
    public val foregroundGroup: Long? get() = number(PROC_STAT_TPGID)

    /** Clock ticks since boot, not wall-clock time. */
    public val startTicks: Long? get() = number(PROC_STAT_START)?.takeIf { it >= 0L }

    private fun locateState(): Int {
        val pidEnd = raw.indexOfFirst { it !in '0'..'9' }
        val hasCommandPrefix = pidEnd > 0 && raw.startsWith(" (", pidEnd)
        val close = raw.lastIndexOf(')')
        if (!hasCommandPrefix || close <= pidEnd + 1) return -1
        val start = skipWhitespace(close + 1)
        if (start == close + 1 || start == raw.length) return -1
        return if (isState(start)) start else -1
    }

    private fun isState(start: Int): Boolean {
        val single = start + 1 == raw.length || raw[start + 1].isWhitespace()
        return single && (raw[start].isLetter() || raw[start] == '?')
    }

    private fun number(field: Int): Long? {
        if (stateIndex < 0) return null
        var start = stateIndex
        repeat(field - PROC_STAT_STATE) { start = skipWhitespace(endOfField(start)) }
        return raw.substring(start, endOfField(start)).toLongOrNull()
    }

    private fun skipWhitespace(from: Int): Int {
        var at = from
        while (at < raw.length && raw[at].isWhitespace()) at++
        return at
    }

    private fun endOfField(from: Int): Int {
        var at = from
        while (at < raw.length && !raw[at].isWhitespace()) at++
        return at
    }
}
