// NEW: the durable api-key store (~/.config/splice/keys.toml, 0600). Until now an api-key head
// authenticated only when the DAEMON's own process environment carried the key — export it after
// the daemon started and the shell saw it but the daemon did not (the #1 documented setup pain).
// KeyStore is the file fallback ApiKeyAuthProvider reads after env and any explicit auth.file:
// `splice key set`, `claude-openrouter login`, or a head's token-capture hook writes here once and the next
// request picks the key up from any shell, with no restart (the store is read on every resolve). Flat `NAME = "value"` subset of TOML —
// we are the only writer, so a tolerant line parser is enough and core stays ktoml-free.
// Lives in core/config beside the layered config it feeds; the path/env readers stay injectable for
// hermetic tests (StatePaths idiom — JVM cannot setenv), since kt-no-system-getenv walls every direct read.
// Writes route through SecureFile.writeAtomic0600 — the single credential-write primitive (#924).
package splice.storage.config

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * One read-modify-write of `keys.toml`, performed while the sibling `.lock` is held.
 *
 * Named rather than left a bare `() -> T` (HD-22) because the seam is the SH-11 invariant itself:
 * whatever runs here may re-read the file and rewrite it knowing no other process can interleave,
 * and — the part the shape cannot say — everything that reads-then-writes MUST be inside one of
 * these. A `set` that read outside the section and wrote inside it would still lose an update, so
 * this type is the boundary of the lost-update fix, not a formatting of `{ … }`.
 *
 * Deliberately private: the lock is KeyStore's own, and nothing outside this file may claim to be
 * running under it.
 */
private fun interface StoreEdit<T> {
    operator fun invoke(): T
}

private class TomlCommentScanner {
    private var quote: Char? = null
    private var escaped = false

    fun startsComment(char: Char): Boolean {
        when {
            escaped -> escaped = false
            startsEscape(char) -> escaped = true
            startsQuote(char) -> quote = char
            quote == char -> quote = null
            startsUnquotedComment(char) -> return true
        }
        return false
    }

    private fun startsEscape(char: Char): Boolean = quote == '"' && char == '\\'

    private fun startsQuote(char: Char): Boolean {
        if (quote != null) return false
        return char == '"' || char == '\''
    }

    private fun startsUnquotedComment(char: Char): Boolean = quote == null && char == '#'
}

/** One validation for ordinary writes and conditional placeholder claims. */
private object KeyEntryValue {
    fun checked(envVar: String, value: String): String {
        require(envVar.matches(envNameRegex)) { "invalid env name '$envVar' (want $envNameRegex)" }
        require(value.isNotBlank()) { "empty key for '$envVar'" }
        // An embedded newline would split the line-oriented store into multiple assignments.
        require('\n' !in value && '\r' !in value) { "key for '$envVar' contains a newline and cannot be stored" }
        return value.trim()
    }
}

public class KeyStore(
    public val path: Path,
    private val log: LogSink = LogSink(DaemonLog::write),
) {
    private val display = DisplayRead()

    /** What a presence surface may say about one stored key (V4-299). */
    public sealed class Presence {
        public data object Stored : Presence()

        public data object Absent : Presence()

        /** The store is there and cannot be read, so the key may still be in it; [why] is the render. */
        public data class Unreadable(val why: String) : Presence()
    }

    /** One tolerant read: the entries, and the rendered failure when the store is present but unreadable. */
    private data class TolerantRead(val entries: Map<String, String>, val unreadable: String?)

    /** The key for [envVar], or null when absent/blank/unreadable. Last assignment wins,
     *  comments (#) and blanks are skipped, single or double quotes stripped. */
    public fun read(envVar: String): String? = display.read().entries[envVar]

    /** Whether [envVar] is stored, for doctor, status, add and the console (V4-299). [read]'s null
     *  cannot tell an unreadable store from an absent key, and those surfaces said "no credential" for
     *  a key still on disk; an unreadable store answers [Presence.Unreadable] with its reason. */
    public fun presence(envVar: String): Presence {
        val read = display.read()
        return when {
            read.unreadable != null -> Presence.Unreadable(read.unreadable)
            envVar in read.entries -> Presence.Stored
            else -> Presence.Absent
        }
    }

    /** Every configured env-var NAME (never the values — safe for `splice key list`). */
    public fun names(): Set<String> = display.read().entries.keys

    /** Insert or replace [envVar] = [value] (0600 atomic write). Preserves sibling entries;
     *  comments are NOT (we are the only writer — hand edits survive only as entries). */
    public fun write(envVar: String, value: String) {
        val checked = KeyEntryValue.checked(envVar, value)
        withStoreLock {
            val next = entriesStrict().toMutableMap()
            next[envVar] = checked
            persist(next)
        }
    }

    /** Placeholder claims share KeyStore's strict read and process lock. This separate collaborator
     *  keeps conditional writes out of the ordinary overwrite/remove API. */
    public val placeholders: PlaceholderEdits = PlaceholderEdits()

    public inner class PlaceholderEdits {
        /** A prior read cannot protect against `splice key set` between that read and this write. */
        public fun writeIfAbsent(envVar: String, value: String): Boolean {
            val checked = KeyEntryValue.checked(envVar, value)
            return withStoreLock {
                val next = entriesStrict().toMutableMap()
                if (envVar in next) {
                    false
                } else {
                    next[envVar] = checked
                    persist(next)
                    true
                }
            }
        }

        /** An operator's intervening key set wins over rollback. */
        public fun unsetIfValue(envVar: String, expected: String): Boolean = withStoreLock {
            val next = entriesStrict().toMutableMap()
            if (next[envVar] != expected) {
                false
            } else {
                next.remove(envVar)
                persist(next)
                true
            }
        }
    }

    /** Remove [envVar]; returns true when it was present. */
    public fun unset(envVar: String): Boolean = withStoreLock {
        val next = entriesStrict().toMutableMap()
        val removed = next.remove(envVar) != null
        if (removed) persist(next)
        removed
    }

    /** The display path's read — [read], [names] and [presence] — with its warning latch: the DR-40
     *  concern, apart from SH-11's mutation path ([entriesStrict]). */
    private inner class DisplayRead {
        // mtime of the corrupt keys.toml version warned about in the CURRENT unreadable episode; null =
        // no active episode. One line per broken version, not one per read: read() runs on auth paths,
        // and a corrupt store must not turn the daemon log into a firehose. MTIME_UNREADABLE stands for
        // "mtime itself unreadable" (an access-indeterminate store) — the old latch INITIALIZED to that
        // same sentinel value, so exactly those stores had their FIRST warning swallowed (DR-40 redo).
        // A healthy read (or proven absence) clears the latch, so a later episode — same mtime or no
        // mtime — warns again. CAS over FileTime (value-equal, no boxed-primitive identity trap), not
        // volatile check-then-set (DR-40 redo 2, the exact DR-9 race: codex's 64-reader probe logged 29
        // warnings across 20 versions). One attempt per caller: the winner logs, same-version losers
        // return, a loser holding a NEWER version logs on its next call.
        private val warnedCorruptMtime = AtomicReference<FileTime?>(null)

        /** Tolerant, but no longer SILENT (DR-40) — an unreadable keys.toml used to be
         *  indistinguishable from an empty one, so readKey reported auth-missing and `splice key
         *  list` corroborated the misdiagnosis while the operator's keys sat intact in a file one
         *  parse error away. Corrupt-vs-empty now differ by a daemon-log line, once per file version
         *  (mtime-gated: read() runs on auth paths and must not firehose the log). Absence is proven by
         *  the read, never a Files.exists pre-gate (DR-40 redo, class law): only NoSuchFile with no
         *  NOFOLLOW path entry is the quiet empty — an untraversable parent, an inaccessible symlink
         *  target, and a dangling link all warn. The failure's render rides along for [presence] (V4-299). */
        fun read(): TolerantRead {
            val read = Cancellables.runCatchingCancellable { parseLines(Files.readAllLines(path)) }
            val failure = read.exceptionOrNull()
            val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            if (failure == null || genuinelyAbsent) {
                warnedCorruptMtime.set(null)
                return TolerantRead(read.getOrDefault(emptyMap()), null)
            } else {
                // MTIME_UNREADABLE only keys the dedup; the warning below is logged either way.
                val mtime = PathProbe.modified(path) ?: MTIME_UNREADABLE
                val seen = warnedCorruptMtime.get()
                if (mtime != seen && warnedCorruptMtime.compareAndSet(seen, mtime)) {
                    // Epistemically honest consequence (DR-40, codex): "your keys are still in the
                    // file" is a claim this branch cannot make — for a dangling link the target is
                    // GONE, and through an untraversable parent the state is unknowable.
                    log(
                        "[keys] $path is UNREADABLE (${SafeFailureText.render(failure)}); treating as empty for " +
                            "display; the path may still reference operator key state, fix or " +
                            "remove it (writes abort rather than clobber)\n",
                    )
                }
                return TolerantRead(emptyMap(), SafeFailureText.render(failure))
            }
        }
    }

    /** SH-11: the MUTATION-path read. PROVEN-absent = legitimately empty (safe to write);
     *  UNREADABLE = unknown state — abort rather than let persist() rebuild a one-key file over
     *  every stored key. Proof of absence is the read throwing NoSuchFile with no NOFOLLOW path
     *  entry (DR-40 redo): the old exists() pre-gate read an inaccessible store as absent, so a
     *  write would rebuild a one-key file — and atomically REPLACE a store symlink — dropping every
     *  sibling. A dangling link aborts too: its entry exists, so seeding would replace it. The
     *  tolerant [entries] stays for the display paths (read/names). */
    private fun entriesStrict(): Map<String, String> =
        Cancellables.runCatchingCancellable { parseLines(Files.readAllLines(path)) }
            .getOrElse {
                val genuinelyAbsent = it is java.nio.file.NoSuchFileException &&
                    !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                check(genuinelyAbsent) {
                    "keys.toml unreadable (${SafeFailureText.render(it)}); refusing to write, " +
                        "existing keys preserved"
                }
                emptyMap()
            }

    private fun parseLines(lines: List<String>): Map<String, String> =
        lines
            .mapNotNull { line ->
                val cut = stripComment(line).trim()
                if (cut.isEmpty() || '=' !in cut) return@mapNotNull null
                val name = cut.substringBefore('=').trim()
                val value = decodeValue(cut.substringAfter('=').trim())
                if (name.matches(envNameRegex) && value.isNotEmpty()) name to value else null
            }
            .toMap()

    /** `#` begins a comment only outside the single/double-quoted value. */
    private fun stripComment(line: String): String {
        val scanner = TomlCommentScanner()
        line.forEachIndexed { index, char ->
            if (scanner.startsComment(char)) return line.substring(0, index)
        }
        return line
    }

    /** Remove one matching quote pair; decode only the escapes [persist] emits. */
    private fun decodeValue(raw: String): String {
        if (raw.length < 2 || raw.first() != raw.last()) return raw
        val inner = raw.substring(1, raw.lastIndex)
        return when (raw.first()) {
            '\'' -> inner
            '"' -> decodeDoubleQuoted(inner)
            else -> raw
        }
    }

    private fun decodeDoubleQuoted(raw: String): String = buildString {
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            val next = raw.getOrNull(index + 1)
            val escape = if (char == '\\') storedEscape(next) else null
            if (escape != null) {
                append(escape)
                index += 2
            } else {
                append(char)
                index += 1
            }
        }
    }

    private fun storedEscape(next: Char?): Char? = next?.takeIf { it == '\\' || it == '"' }

    /** SH-11: cross-process mutation lock on a sibling `.lock` (the G1 lesson applied to
     *  keys.toml — a human `splice key set` racing a token-capture hook is a real interleaving).
     *  tryLock poll: a same-JVM overlap throws instead of queueing, so held-is-held either way.
     *  Bounded, then FAILS LOUDLY — an unlocked concurrent RMW is the exact lost-update this
     *  exists to prevent, so unlike the read-mostly credential refresh there is no unlocked
     *  degrade for a WRITE. Holds are microseconds; 5s of contention means something is wedged. */
    private fun <T> withStoreLock(block: StoreEdit<T>): T = KeyStoreJvmWrites.locked {
        val lockPath = path.resolveSibling("${path.fileName}.lock")
        lockPath.parent?.let { Files.createDirectories(it) }
        FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = acquireBounded(channel)
            try {
                block()
            } finally {
                lock.release()
            }
        }
    }

    /** The tryLock poll half of [withStoreLock] (split: depth wall). Throws on a wedged peer. */
    private fun acquireBounded(channel: FileChannel): java.nio.channels.FileLock {
        val deadline = System.currentTimeMillis() + LOCK_WAIT_MS
        while (true) {
            val lock = try {
                channel.tryLock()
            } catch (failure: OverlappingFileLockException) {
                HandledFailures.record("key_store.overlapping_lock", failure, log)
                null // held by this JVM via another channel — same contention, same poll
            }
            if (lock != null) return lock
            check(System.currentTimeMillis() < deadline) {
                "keys.toml locked by a peer for over ${LOCK_WAIT_MS}ms; refusing to write, existing keys preserved"
            }
            Thread.sleep(LOCK_POLL_MS)
        }
    }

    private fun persist(entries: Map<String, String>) {
        val text = buildString {
            appendLine("# splice api keys: password-equivalent, keep 0600, never commit.")
            appendLine("# Written by `splice key set` / `<head> login` / a head's token-capture hook.")
            entries.toSortedMap().forEach { (name, value) ->
                val encoded = value.replace("\\", "\\\\").replace("\"", "\\\"")
                appendLine("$name = \"$encoded\"")
            }
        }
        SecureFile.writeAtomic0600(path, text)
    }
}

// Companion dissolved (Kotlin style law, 2026-08-16 — HD-M8). The constants keep their names at
// file scope, where `private` means file-private; the factory could not follow them there (a
// top-level function is banned) and could not become a KeyStore member either — it computes the
// path the constructor is GIVEN — so it takes the migration's pattern 5: a named object.
// FILE SCOPE ON PURPOSE: one compiled Regex for the whole file, not one per KeyStore instance.
// `internal`, not file-private (review 2026-08-28, PR 99): TokenCaptureSpec validates its
// own envVar against THIS regex rather than a second copy, because that value reaches a bare
// unquoted command word in a generated bash hook — the check has to fire where the spec is
// BUILT, not only when the generated script finally calls `splice key set`.
// `public` since the :client extraction (restructure §2.3): TokenCaptureSpec moved to :client, so
// the same one-copy argument now crosses a MODULE boundary and `internal` would force the second
// copy the comment above exists to prevent. The consumer is named, so this is an API, not a leak.
public val envNameRegex: Regex = Regex("[A-Z][A-Z0-9_]*")

/** The warned-version sentinel for a store whose mtime cannot even be statted (DR-40): a real
 *  FileTime with a value no filesystem produces, value-equal across creations. */
private val MTIME_UNREADABLE: FileTime = FileTime.fromMillis(Long.MIN_VALUE)

/** Serializes same-JVM channel lifetimes before the separate cross-process file lock is opened. */
private object KeyStoreJvmWrites {
    private val lock = ReentrantLock()

    fun <T> locked(edit: StoreEdit<T>): T {
        check(lock.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            "keys.toml locked by this process; refusing to write, existing keys preserved"
        }
        return try {
            edit()
        } finally {
            lock.unlock()
        }
    }
}

// SH-11 mutation lock: holds are microseconds (parse + atomic write); 5s of contention
// means a wedged peer, and the loud failure preserves the store.
private const val LOCK_WAIT_MS = 5_000L
private const val LOCK_POLL_MS = 25L

/** Where [KeyStore] lives when nothing overrides it — the `KeyStore(KeyStorePath.defaultPath())`
 *  pairing every call site already spelled out, with the companion's namespace made explicit. */
public object KeyStorePath {

    /** keys.toml beside splice.toml: SPLICE_CONFIG's sibling when set, else XDG
     *  (~/.config/splice). Mirrors TopologyLoader.configPath so test rigs stay hermetic. */
    public fun defaultPath(envReader: EnvReader = EnvReader(System::getenv)): Path {
        val override = envReader("SPLICE_CONFIG")
        if (override != null) {
            return Paths.get(UserHome.expand(override, envReader)).resolveSibling("keys.toml")
        }
        val xdg = envReader("XDG_CONFIG_HOME")
        val base = if (xdg != null) Paths.get(xdg) else UserHome.dir(envReader).resolve(".config")
        return base.resolve("splice").resolve("keys.toml")
    }
}
