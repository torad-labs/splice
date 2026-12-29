package splice.app.desktop.setup

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.runToEnd
import splice.client.desktop.DesktopAppConfig
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopPrograms
import splice.desktop.testing.DesktopFixtures
import splice.launch.install.GeminiShim
import splice.lifecycle.seatd.SeatdInstaller
import splice.lifecycle.seatd.SeatdRehearsal
import splice.storage.install.seatdPipePinDocument
import java.io.BufferedReader
import java.io.File
import java.net.InetSocketAddress
import java.net.JarURLConnection
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class SeatdPinnedLaunchTest(@param:TempDir private val home: Path) {
    private val bundledVersion = requireNotNull(JsonScalars.str(seatdPipePinDocument, "version"))
    private val exchangeKeys = listOf("linux-x86_64", "linux-aarch64", "darwin-x86_64", "darwin-arm64")
    private val share = home.resolve("share")
    private val launch = home.resolve("state/desktop-launch")
    private val shim = home.resolve(".local/lib/splice/gemini/claude")
    private val claude = home.resolve("bin/claude")

    @Test
    fun `an activated pin is laid before installation and only the next launch takes the new binary`() {
        executable(claude, "#!/bin/sh\nprintf 'claude:%s\\n' \"\$1\"\n")
        boot("2.3.4")
        assertEquals("claude:gemini-model", desktop())
        assertEquals("claude:gemini-model", run(shim, "gemini-model"))
        companion("2.3.4")

        val running = child(launch, claude.toString(), "gemini-model", hold = true)
        try {
            val report = running.inputStream.bufferedReader()
            assertEquals("2.3.4:--program", report.readLine())
            boot("2.4.0")
            assertEquals("2.3.4:--program", desktop()) // The old pipe stays in use until aftercare.
            assertEquals("claude:gemini-model", run(shim, "gemini-model"))

            companion("2.4.0") // Aftercare makes precisely the already-laid path executable.
            assertEquals("2.4.0:--program", desktop())
            assertEquals("2.4.0:--agy", run(shim, "gemini-model"))
            running.outputStream.close()
            assertEquals("still:2.3.4", report.readLine())
            assertEquals(0, running.waitFor())
        } finally {
            running.destroy()
        }
    }

    @Test
    fun `code-pipe repairs a missing installation only after consent and prints just the executable`() {
        val fixture = SeatdRehearsal(EnvReader { null }).release(bundledVersion, "#!/bin/sh\nprintf 'repaired\\n'\n")
        val pin = Files.writeString(home.resolve("pin.json"), fixture.pin)
        val choice = Files.createDirectories(home.resolve("state")).resolve("seatd.json")
        val command = listOf("splice.app.MainKt", "desktop", "code-pipe")
        mirror({ fixture.archive }, ConcurrentLinkedQueue()) { url ->
            Files.writeString(choice, """{"choice":"declined"}""")
            val declined = installer(pin, url, command).start()
            val help = declined.inputStream.bufferedReader().readText()
            assertEquals(1, declined.waitFor(), help)
            assertTrue("splice doctor" in help && "setup --update" in help)
            val pipe = share.resolve("seatd/$bundledVersion/seatd-pipe")
            assertTrue(Files.notExists(pipe))

            Files.writeString(choice, """{"choice":"opted_in"}""")
            val repair = runToEnd(installer(pin, url, command, separateErrors = true))
            assertEquals(0, repair.code, repair.err)
            val stdout = repair.out.trimEnd().lines()
            assertEquals(1, stdout.size, repair.out)
            val resolved = Path.of(stdout.single())
            assertTrue(Files.isSameFile(pipe, resolved))
            assertEquals("repaired", run(resolved, "--agy"))
        }
    }

    @Test
    fun `same-version aftercare switches already-laid launchers only after verification`() {
        val version = bundledVersion
        val old = laidOriginal(version)
        val next = SeatdRehearsal(EnvReader { null }).release(version, "#!/bin/sh\nprintf 'replacement\\n'\n")
        val pin = Files.writeString(home.resolve("recut.json"), next.pin)
        val served = AtomicReference(old.archive)
        val downloads = ConcurrentLinkedQueue<String>()
        mirror({ served.get() }, downloads) { url ->
            aftercare(pin, url)
            assertEquals("original", run(shim, "gemini-model"))
            assertEquals("original", desktop())
            assertEquals(1, downloads.size, "the invalid archive must actually have been fetched")
            served.set(next.archive)
            aftercare(pin, url)
            assertEquals("replacement", desktop())
            val beforeRepeat = downloads.size
            aftercare(pin, url)
            assertEquals(beforeRepeat, downloads.size, "repeating the update must not request an archive")
        }
        assertEquals("replacement", run(shim, "gemini-model"))
        assertEquals("replacement", desktop())
        assertEquals("original", run(saved().single().resolve("seatd")))
    }

    @Test
    fun `a broken or missing exchange library leaves the launchers on the original and the next update still works`() {
        val version = bundledVersion
        laidOriginal(version)
        val next = SeatdRehearsal(EnvReader { null }).release(version, "#!/bin/sh\nprintf 'replacement\\n'\n")
        val pin = Files.writeString(home.resolve("recut.json"), next.pin)
        val downloads = ConcurrentLinkedQueue<String>()
        mirror({ next.archive }, downloads) { url ->
            val broken = attempts(pin, url, brokenLibraryClasspath())
            val missing = attempts(pin, url, classpathWithoutExchange())

            assertEquals(2, broken.size, broken.toString())
            for (line in broken) {
                assertTrue("ATOMIC_ACTIVATION_FAILED" in line, line)
                assertTrue("The existing installation was not changed" in line, line)
                assertTrue("directory-exchange library could not be loaded" in line, line)
            }
            assertEquals(2, missing.size, missing.toString())
            for (line in missing) {
                assertTrue("ATOMIC_ACTIVATION_FAILED" in line, line)
                assertTrue("The existing installation was not changed" in line, line)
                assertTrue("does not include its directory-exchange library" in line, line)
            }
            assertEquals(4, downloads.size, "each attempt must really have fetched and verified the archive")
            assertEquals("original", desktop())
            assertEquals("original", run(shim, "gemini-model"))
            assertEquals(emptyList<Path>(), staging())
            assertEquals(emptyList<Path>(), saved())

            aftercare(pin, url)
            assertEquals("replacement", desktop())
            assertEquals("replacement", run(shim, "gemini-model"))
            assertEquals("original", run(saved().single().resolve("seatd")))
        }
    }

    @Test
    fun `two different replacements in one fresh JVM each reach the launchers and keep the previous seatd runnable`() {
        val version = bundledVersion
        laidOriginal(version)
        val rehearsal = SeatdRehearsal(EnvReader { null })
        val first = rehearsal.release(version, "#!/bin/sh\nprintf 'first\\n'\n")
        val second = rehearsal.release(version, "#!/bin/sh\nprintf 'second\\n'\n")
        val firstPin = Files.writeString(home.resolve("recut-first.json"), first.pin)
        val secondPin = Files.writeString(home.resolve("recut-second.json"), second.pin)
        val queue = ConcurrentLinkedQueue(listOf(first.archive, second.archive))
        mirror({ queue.poll() }, ConcurrentLinkedQueue()) { url ->
            val proc = installer(
                firstPin,
                url,
                listOf(SeatdSuccessiveFixture::class.java.name, firstPin.toString(), secondPin.toString()),
            ).start()
            try {
                val output = proc.inputStream.bufferedReader()
                val go = proc.outputStream.bufferedWriter()

                assertEquals("Installed", resultOf(output))
                assertEquals("first", desktop())
                assertEquals("first", run(shim, "gemini-model"))
                assertEquals(emptyList<Path>(), staging())
                assertEquals(listOf("original"), saved().map { run(it.resolve("seatd")) })

                go.write("\n")
                go.flush()
                assertEquals("Installed", resultOf(output))
                assertEquals("second", desktop())
                assertEquals("second", run(shim, "gemini-model"))
                assertEquals(emptyList<Path>(), staging())
                assertEquals(listOf("first"), saved().map { run(it.resolve("seatd")) })

                go.close()
                assertEquals(0, proc.waitFor(), output.readText())
            } finally {
                proc.destroyForcibly()
            }
        }
    }

    /** The version's original seatd laid on disk and launched by Desktop and the Gemini shim, as a person has it. */
    private fun laidOriginal(version: String): SeatdRehearsal.Release {
        executable(claude, "#!/bin/sh\nexit 9\n")
        boot(version)
        val old = SeatdRehearsal(EnvReader { null }).release(version, "#!/bin/sh\nprintf 'original\\n'\n")
        val live = Files.createDirectories(share.resolve("seatd/$version"))
        val tar = Files.write(home.resolve("published.tgz"), old.archive)
        run(Path.of("/usr/bin/tar"), "-xf", tar.toString(), "-C", live.toString(), "--strip-components=1")
        check(live.resolve("seatd").toFile().setExecutable(true))
        Files.writeString(home.resolve("state/seatd.json"), """{"choice":"opted_in"}""")
        assertEquals("original", desktop())
        return old
    }

    /** Serves the next archive from [next] to every request, answering 404 once it has none. */
    private fun mirror(next: () -> ByteArray?, requests: ConcurrentLinkedQueue<String>, body: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { request ->
            requests.add(request.requestURI.path)
            val bytes = next()
            if (bytes == null) {
                request.sendResponseHeaders(404, -1)
                request.close()
            } else {
                request.sendResponseHeaders(200, bytes.size.toLong())
                request.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            body("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun staging(): List<Path> = Files.list(share.resolve("seatd")).use { children ->
        children.filter { it.fileName.toString().startsWith(".staging-") }.toList()
    }

    private fun saved(): List<Path> {
        val folder = share.resolve("seatd/.rollback")
        return if (Files.isDirectory(folder)) Files.list(folder).use { it.toList() } else emptyList()
    }

    private fun aftercare(pin: Path, url: String) {
        val command = listOf("splice.app.MainKt", "upgrade", "--aftercare", "--auto")
        val proc = installer(pin, url, command).start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), output)
    }

    /** Two install attempts in one fresh JVM on [classpath]; one line per attempt, as the person reads it. */
    private fun attempts(pin: Path, url: String, classpath: String): List<String> {
        val proc = installer(pin, url, listOf(SeatdAttemptsFixture::class.java.name), classpath).start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), output)
        return output.lines().filter { it.startsWith(RESULT) }.map { it.removePrefix(RESULT) }
    }

    private fun resultOf(output: BufferedReader): String {
        while (true) {
            val line = output.readLine() ?: error("the installer ended before reporting")
            if (line.startsWith(RESULT)) return line.removePrefix(RESULT)
        }
    }

    /** The program [command] of a fresh JVM that installs [pin]'s seatd from [url], its errors in its output unless
     *  [separateErrors]. */
    private fun installer(
        pin: Path,
        url: String,
        command: List<String>,
        classpath: String = System.getProperty("java.class.path"),
        separateErrors: Boolean = false,
    ): ProcessBuilder {
        val java = Path.of(System.getProperty("java.home"), "bin/java").toString()
        return ProcessBuilder(
            listOf(java, "-Duser.home=$home", "-Dsplice.seatdPinFile=$pin") + listOf("-cp", classpath) + command,
        ).redirectErrorStream(!separateErrors).apply {
            environment().clear()
            environment().putAll(
                mapOf(
                    "HOME" to home.toString(),
                    "PATH" to "/usr/bin:/bin",
                    "SPLICE_SHARE_DIR" to share.toString(),
                    "SPLICE_STATE_DIR" to home.resolve("state").toString(),
                    "SPLICE_BIN_DIR" to home.resolve("local-bin").toString(),
                    "SPLICE_RELEASE_BASE_URL" to url,
                ),
            )
        }
    }

    /** A classpath whose packaged exchange library is a file that is not a shared library, for every platform. */
    private fun brokenLibraryClasspath(): String {
        val name = System.mapLibraryName("splice_exchange")
        val broken = home.resolve("broken-exchange")
        for (key in exchangeKeys) {
            val library = Files.createDirectories(broken.resolve("seatd-exchange/$key")).resolve(name)
            Files.writeString(library, "this is not a shared library")
        }
        return broken.toString() + File.pathSeparator + System.getProperty("java.class.path")
    }

    /** The running classpath with the packaged exchange library removed from whichever entry carries it. */
    private fun classpathWithoutExchange(): String {
        val running = System.getProperty("java.class.path").split(File.pathSeparator)
        val stripped = Files.createDirectories(home.resolve("stripped-classpath"))
        val name = System.mapLibraryName("splice_exchange")
        val jars = exchangeKeys.flatMap { key ->
            javaClass.classLoader.getResources("seatd-exchange/$key/$name").toList()
        }.filter { it.protocol == "jar" }.map { resource ->
            Path.of((resource.openConnection() as JarURLConnection).jarFileURL.toURI()).toRealPath()
        }.toSet()
        val entries = running.mapIndexed { index, text ->
            val entry = Path.of(text)
            val copy = stripped.resolve(index.toString())
            when {
                Files.isDirectory(entry.resolve(EXCHANGE)) -> {
                    entry.toFile().copyRecursively(copy.toFile())
                    copy.resolve(EXCHANGE).toFile().deleteRecursively()
                    copy.toString()
                }
                jars.isNotEmpty() && Files.isRegularFile(entry) && entry.toRealPath() in jars -> {
                    withoutExchange(entry, copy)
                    copy.toString()
                }
                else -> text
            }
        }
        assertTrue(entries != running, "the packaged exchange library was on no classpath entry")
        return entries.joinToString(File.pathSeparator)
    }

    private fun withoutExchange(jar: Path, copy: Path) {
        ZipFile(jar.toFile()).use { zip ->
            ZipOutputStream(Files.newOutputStream(copy)).use { out ->
                zip.entries().asSequence()
                    .filterNot { it.name.startsWith(EXCHANGE) }
                    .forEach { item -> copyZipEntry(zip, item, out) }
            }
        }
    }

    private fun copyZipEntry(zip: ZipFile, item: ZipEntry, out: ZipOutputStream) {
        out.putNextEntry(ZipEntry(item.name))
        zip.getInputStream(item).use { it.copyTo(out) }
        out.closeEntry()
    }

    private fun boot(version: String) {
        val pinDir = Files.createDirectories(home.resolve("pin-$version"))
        val pin = JsonObject(requireNotNull(seatdPipePinDocument) + ("version" to JsonPrimitive(version)))
        Files.writeString(pinDir.resolve("seatd.json"), pin.toString())
        val cp = "$pinDir${File.pathSeparator}${System.getProperty("java.class.path")}"
        val java = Path.of(System.getProperty("java.home"), "bin/java")
        val ran = runToEnd(prepared(java, listOf("-cp", cp, SeatdBootFixture::class.java.name, home.toString())))
        assertEquals(0, ran.code, ran.out)
    }

    /** A copy as splice lays it: the `seatd` program with `seatd-pipe` beside it. */
    private fun companion(version: String) {
        executable(share.resolve("seatd/$version/seatd"), "#!/bin/sh\nexit 0\n")
        pipe(version)
    }

    private fun pipe(version: String) = executable(
        share.resolve("seatd/$version/seatd-pipe"),
        """
        #!/bin/sh
        printf '%s:%s\n' '$version' "$1"
        if [ "${'$'}{HOLD:-}" = 1 ]; then
          read -r ignored
          printf 'still:%s\n' '$version'
        fi
        """.trimIndent() + "\n",
    )

    private fun executable(path: Path, body: String) {
        Files.createDirectories(path.parent)
        Files.writeString(path, body)
        check(path.toFile().setExecutable(true))
    }

    private fun desktop(): String = run(launch, claude.toString(), "gemini-model")

    private fun run(program: Path, vararg args: String): String {
        val proc = child(program, *args)
        val output = proc.inputStream.bufferedReader().readText().trimEnd()
        assertEquals(0, proc.waitFor(), output)
        return output
    }

    private fun child(program: Path, vararg args: String, hold: Boolean = false): Process =
        prepared(program, args.toList()).apply { if (hold) environment()["HOLD"] = "1" }.start()

    /** [program] with [args] as the person runs it from the fixture home, its errors in its output. */
    private fun prepared(program: Path, args: List<String>): ProcessBuilder =
        ProcessBuilder(listOf(program.toString()) + args).redirectErrorStream(true).apply {
            environment().clear()
            environment()["HOME"] = home.toString()
            environment()["PATH"] = "${claude.parent}:/usr/bin:/bin"
        }
}

private const val RESULT = "RESULT "
private const val EXCHANGE = "seatd-exchange/"

private fun described(result: SeatdInstaller.Result): String = when (result) {
    is SeatdInstaller.Result.Failed -> "${result.kind}: ${result.message}"
    is SeatdInstaller.Result.Installed -> "Installed" + (result.cleanupNotice?.let { " $it" } ?: "")
    is SeatdInstaller.Result.AlreadyInstalled -> "AlreadyInstalled"
}

/** Two install attempts in one fresh JVM, each reported as the person would read it. */
object SeatdAttemptsFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        val installer = SeatdInstaller()
        repeat(2) { println(RESULT + described(installer.install())) }
    }
}

/** One fresh JVM that installs each pin in turn, waiting for a line on stdin after each so the test can look. */
object SeatdSuccessiveFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        // No other companion is running in this rehearsal. The host may have hidden seatd processes.
        val proc = Files.createDirectory(Path.of(args.first()).resolveSibling("proc"))
        val installer = SeatdRehearsal(EnvReader(System::getenv)).pinnedInstaller(proc)
        val go = System.`in`.bufferedReader()
        for (pin in args) {
            System.setProperty("splice.seatdPinFile", pin)
            println(RESULT + described(installer.install()))
            System.out.flush()
            go.readLine()
        }
    }
}

/** Fresh-JVM fixture: each release loads only its own bundled-resource stand-in. No daemon or Desktop is started. */
object SeatdBootFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        val home = Path.of(args.single())
        val state = home.resolve("state")
        val vars = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to home.resolve("config").toString(),
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_SHARE_DIR" to home.resolve("share").toString(),
        )
        val env = EnvReader { vars[it] }
        val records = DesktopRecords(state.resolve("desktop.json")) {}
        val app = DesktopAppMode(records, DesktopAppLibrary(DesktopAppConfig(env)), DesktopPrograms(state, env))
        DesktopFixtures.within(home.resolve("managed-settings.json")) {
            val door = "http://127.0.0.1:4567/door"
            if (records.get().appId == null) app.putIn(door) else app.refreshed(door)
        }
        GeminiShim(env).lay()
    }
}
