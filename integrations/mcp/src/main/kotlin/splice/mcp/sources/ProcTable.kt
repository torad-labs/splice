// NEW: Oct 12, 2026 — the machine's process table as the MCP memory measurement reads it (docs/specs/mcp-hub.md,
// step 5's measured savings). Read-only, and only these files under /proc/<pid>: stat (the parent), exe (which
// program), cmdline (the command words, to tell which server a copy runs), cgroup (which slice and scope it runs in),
// smaps_rollup (PSS) and status (RSS).
// Never environ. The command words are compared and dropped: nothing here keeps, logs or serves them, because an
// argument can carry a secret.
package splice.mcp.sources

import splice.core.util.HandledFailures
import splice.storage.process.LinuxProc
import splice.storage.process.linuxProcRoot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

// why: /proc reports memory in kB (KiB); the route answers bytes.
private const val KIB = 1024L

/** One look at the process table: every live process and its parent, read once per measurement. */
internal class ProcTable(root: Path = linuxProcRoot) {
    private val proc = LinuxProc(root)
    private val parents: Map<Long, Long> = readParents()
    private val children: Map<Long, List<Long>> = parents.entries.groupBy({ it.value }, { it.key })

    public val pids: Set<Long> get() = parents.keys

    public fun childrenOf(pid: Long): List<Long> = children[pid].orEmpty()

    public fun parentOf(pid: Long): Long? = parents[pid]

    /** Whether [pid] runs in the systemd slice named [slice]: its cgroup path (cgroup v2, `0::/...`) holds the slice
     *  as one of its segments. A process that ended or can't be read is in none. */
    public fun inSlice(pid: Long, slice: String): Boolean = try {
        proc.lines(pid, "cgroup").any { line -> slice in line.substringAfterLast(':').split('/') }
    } catch (failure: IOException) {
        HandledFailures.record("proc_table.in_slice", failure)
        false
    }

    /** [pid] and every process under it: a server with the wrapper layers (npm exec, sh -c) that started it. */
    public fun subtree(pid: Long): List<Long> {
        val out = ArrayList<Long>()
        val stack = ArrayDeque(listOf(pid))
        while (stack.isNotEmpty()) {
            val next = stack.removeLast()
            out += next
            childrenOf(next).forEach(stack::addLast)
        }
        return out
    }

    /** The program a process runs, or null where it has ended or belongs to another user. */
    public fun exe(pid: Long): String? = try {
        Files.readSymbolicLink(proc.executable(pid)).toString()
    } catch (failure: IOException) {
        HandledFailures.record("proc_table.read_exe_io", failure)
        null
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("proc_table.read_exe_unsupported", failure)
        null
    }

    /** The command words joined by spaces, for matching against a declared server and nothing else. */
    public fun words(pid: Long): String = try {
        proc.arguments(pid).replace('\u0000', ' ').trim()
    } catch (failure: IOException) {
        HandledFailures.record("proc_table.read_cmdline", failure)
        ""
    }

    /** What a process holds: its PSS, its share of the pages it shares, or its RSS where the rollup can't be read. */
    public fun memory(pid: Long): ProcMemory? =
        kib(pid, "smaps_rollup", "Pss:")?.let { ProcMemory(it * KIB, pss = true) }
            ?: rss(pid)?.let { ProcMemory(it, pss = false) }

    /** Everything a process has resident, shared pages counted whole: what one copy costs when it runs alone. */
    public fun rss(pid: Long): Long? = kib(pid, "status", "VmRSS:")?.times(KIB)

    private fun kib(pid: Long, file: String, key: String): Long? = try {
        proc.lines(pid, file).firstOrNull { it.startsWith(key) }
            ?.removePrefix(key)?.trim()?.substringBefore(' ')?.toLongOrNull()
    } catch (failure: IOException) {
        HandledFailures.record("proc_table.read_kib", failure)
        null
    }

    private fun readParents(): Map<Long, Long> = buildMap {
        for (pid in proc.pids()) readParent(pid)?.let { put(pid, it) }
    }

    private fun readParent(pid: Long): Long? = try {
        proc.stat(pid)?.parent
    } catch (failure: IOException) {
        HandledFailures.record("proc_table.read_stat", failure)
        null
    }
}

/** A process's memory in bytes, and whether it is PSS ([pss]) or the RSS read where PSS could not be. */
internal data class ProcMemory(public val bytes: Long, public val pss: Boolean)
