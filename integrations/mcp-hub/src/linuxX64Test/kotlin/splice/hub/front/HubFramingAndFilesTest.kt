@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.front

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.O_CREAT
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.chmod
import platform.posix.close
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.mkdtemp
import platform.posix.mkfifo
import platform.posix.open
import platform.posix.rmdir
import platform.posix.symlink
import platform.posix.unlink
import platform.posix.write
import splice.hub.http.DaemonResponseParser
import splice.hub.http.Head
import splice.hub.http.OK
import splice.hub.io.Bytes
import splice.hub.lifecycle.HubFileReadResult
import splice.hub.lifecycle.HubFiles
import splice.hub.lifecycle.HubSafeFileReader
import splice.hub.lifecycle.HubStateReader
import splice.hub.lifecycle.HubStateWriter
import splice.hub.lifecycle.StateWriteOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HubFramingAndFilesTest {
    @Test
    fun daemonParserDechunksMultiByteUtf8AcrossChunkBoundaries() {
        val payload = "café 🎉".encodeToByteArray()
        val raw = Bytes()
        raw.append("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
        // Emit one byte per chunk so every multi-byte UTF-8 sequence splits across chunks.
        for (b in payload) {
            raw.append("1;ext=a\r\n")
            raw.append(byteArrayOf(b))
            raw.append("\r\n")
        }
        raw.append("0\r\nX-Trailer: ok\r\n\r\n")

        val parsed = assertNotNull(DaemonResponseParser().parse(raw))
        assertEquals(OK, parsed.status)
        assertEquals("café 🎉", parsed.body)
    }

    @Test
    fun daemonParserRejectsMalformedTruncatedAndSmuggledResponses() {
        val bad = listOf(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nabc",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nabXX0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\nab\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nab\r\n0\r\n\r\nextra",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nab\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nContent-Length: 4\r\n\r\nabcd",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\nabcd",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nabc",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nabc",
            "HTTP/2 200 OK\r\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 99 Bad\r\nContent-Length: 0\r\n\r\n",
        )
        for (text in bad) {
            assertNull(DaemonResponseParser().parse(bytesOf(text)), "expected rejection for: $text")
        }
    }

    @Test
    fun daemonParserEnforcesHeaderAndBodyBounds() {
        val overHeader = bytesOf("HTTP/1.1 200 OK\r\nX-Pad: ${"a".repeat(PAD_LEN)}\r\n\r\nok")
        assertNull(DaemonResponseParser(maxHeaders = SMALL_HEADER_CAP, maxBody = PAD_LEN).parse(overHeader))

        val overFixed = bytesOf("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello")
        assertNull(DaemonResponseParser(maxHeaders = LARGE_HEADER_CAP, maxBody = SMALL_BODY_CAP).parse(overFixed))

        val overChunked = bytesOf(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n",
        )
        assertNull(DaemonResponseParser(maxHeaders = LARGE_HEADER_CAP, maxBody = SMALL_BODY_CAP).parse(overChunked))

        val exact = bytesOf("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nokay")
        val parser = DaemonResponseParser(maxHeaders = LARGE_HEADER_CAP, maxBody = SMALL_BODY_CAP)
        assertEquals("okay", parser.parse(exact)?.body)
    }

    @Test
    fun headRejectsDuplicateContentLengthAndTransferEncoding() {
        assertFalse(Head("POST /mcp/ HTTP/1.1\r\nContent-Length: 2\r\nContent-Length: 2").valid())
        assertFalse(Head("POST /mcp/ HTTP/1.1\r\nTransfer-Encoding: chunked").valid())
        assertFalse(Head("POST /mcp/ HTTP/1.1\r\nContent-Length: +2").valid())
        assertFalse(Head("POST /mcp/ HTTP/1.1\r\nContent-Length: 1, 2").valid())
        val ok = Head("POST /mcp/ HTTP/1.1\r\nContent-Length: 3")
        assertTrue(ok.valid())
        assertEquals(EXPECTED_BODY_LEN, ok.length())
    }

    @Test
    fun safeReadersRejectSymlinksFifosOversizedAndPublicKeys() {
        val dir = tempDir()
        val hub = "$dir/mcp-hub"
        mkdir(hub, MODE_DIR_PRIVATE)
        try {
            val real = "$dir/real.txt"
            writeRaw(real, "secret-value\n", MODE_FILE_PRIVATE)
            val link = "$dir/link.txt"
            symlink(real, link)
            val fifo = "$dir/pipe"
            assertEquals(0, mkfifo(fifo, MODE_FILE_PRIVATE_U))

            val reader = HubSafeFileReader(maxBytes = SMALL_HEADER_CAP, requirePrivate = true)
            assertEquals(HubFileReadResult.Content("secret-value\n"), reader.read(real))
            assertTrue(reader.read(link) is HubFileReadResult.Failed, "symlink must be refused")
            assertTrue(reader.read(fifo) is HubFileReadResult.Failed, "FIFO must fail closed without hanging")

            val big = "$dir/big.txt"
            writeRaw(big, "x".repeat(OVERSIZED_LEN), MODE_FILE_PRIVATE)
            assertTrue(reader.read(big) is HubFileReadResult.Failed, "oversized file must be refused")

            val mgmt = "$dir/mgmt-key"
            writeRaw(mgmt, "mgmt-secret\n", MODE_FILE_PUBLIC)
            val files = HubFiles(hub)
            assertEquals("", files.mgmtKey(), "non-private mgmt-key must fail closed")
            assertEquals(0, chmod(mgmt, MODE_FILE_PRIVATE_U))
            assertEquals("mgmt-secret", files.mgmtKey())

            unlink(mgmt)
            symlink(real, mgmt)
            assertEquals("", files.mgmtKey(), "symlinked mgmt-key must fail closed")
            unlink(mgmt)
            assertEquals(0, mkfifo(mgmt, MODE_FILE_PRIVATE_U))
            assertEquals("", files.mgmtKey(), "FIFO mgmt-key must fail closed without hanging")

            assertNull(HubStateReader().load("$hub/front.json"))
            assertFailsWith<IllegalStateException> { HubStateReader().load(link) }
            assertFailsWith<IllegalStateException> { HubStateReader().load(fifo) }

            unlink(link)
            unlink(fifo)
            unlink(big)
            unlink(real)
            unlink(mgmt)
        } finally {
            rmdir(hub)
            rmdir(dir)
        }
    }

    @Test
    fun stateWriterUsesExclusiveTempAndReportsAmbiguousCommitAfterRename() {
        val dir = tempDir()
        val target = "$dir/front.json"
        val decoy = "$dir/decoy.json"
        val firstTmp = "$target.${getpid()}.0.tmp"
        try {
            val logs = ArrayList<String>()
            writeRaw(decoy, "untouched", MODE_FILE_PRIVATE)
            symlink(decoy, firstTmp)
            assertEquals(StateWriteOutcome.FAILED, HubStateWriter(logs::add) { true }.write(target, """{"v":0}"""))
            assertEquals(HubFileReadResult.Content("untouched"), HubSafeFileReader().read(decoy))

            unlink(firstTmp)
            writeRaw(firstTmp, "taken", MODE_FILE_PRIVATE)
            assertEquals(StateWriteOutcome.FAILED, HubStateWriter(logs::add) { true }.write(target, """{"v":0}"""))
            assertEquals(HubFileReadResult.Content("taken"), HubSafeFileReader().read(firstTmp))
            assertEquals(HubFileReadResult.Missing, HubSafeFileReader().read(target))
            unlink(firstTmp)

            val committed = HubStateWriter(logs::add) { true }.write(target, """{"v":1}""")
            assertEquals(StateWriteOutcome.COMMITTED, committed)

            val ambiguous = HubStateWriter(logs::add) { false }.write(target, """{"v":2}""")
            assertEquals(StateWriteOutcome.AMBIGUOUS, ambiguous)
            assertEquals(HubFileReadResult.Content("""{"v":2}"""), HubSafeFileReader().read(target))
            assertTrue(logs.any { it.contains("ambiguous") })

            unlink(target)
            unlink(decoy)
        } finally {
            rmdir(dir)
        }
    }

    private fun bytesOf(text: String): Bytes = Bytes().also { it.append(text) }

    private fun tempDir(): String = memScoped {
        val pattern = "/tmp/splice-hub-test-XXXXXX".cstr.getPointer(this)
        checkNotNull(mkdtemp(pattern)).toKString()
    }

    private fun writeRaw(path: String, text: String, mode: Int) {
        val fd = open(path, O_WRONLY or O_CREAT or O_TRUNC, mode)
        check(fd >= 0)
        try {
            val bytes = text.encodeToByteArray()
            bytes.usePinned { write(fd, it.addressOf(0), bytes.size.convert()) }
        } finally {
            close(fd)
        }
        chmod(path, mode.toUInt())
    }
}

private const val PAD_LEN = 64
private const val SMALL_HEADER_CAP = 32
private const val LARGE_HEADER_CAP = 128
private const val SMALL_BODY_CAP = 4
private const val EXPECTED_BODY_LEN = 3
private const val OVERSIZED_LEN = 40
private const val MODE_DIR_PRIVATE = 0x1C0u // 0700
private const val MODE_FILE_PRIVATE = 0x180 // 0600
private const val MODE_FILE_PRIVATE_U = 0x180u
private const val MODE_FILE_PUBLIC = 0x1A4 // 0644
