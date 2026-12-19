// NEW: Nov 12, 2026: a release publishes one jar per platform beside the jar that holds all four. Each native
// code-mode host is about 27 MB, so the jar of all four carries all four hosts and an install or an upgrade needs
// only its own.
//
// A PLATFORM'S JAR IS THE JAR OF ALL FOUR WITH THE OTHER THREE CUT OUT, entry for entry what a build told to ship
// that platform alone holds: the other platforms' native hosts, and their line in the two reports the fat jar
// carries about its own contents (PlatformReports). The reports are cut the same way.
package splice.release

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** The two reports of its own contents a fat jar carries. */
private const val BOM = "META-INF/bom.cdx.json"
private const val LICENSES = "META-INF/dependency-licenses.json"

// why: a megabyte a read keeps a large host payload to a few hundred reads.
private const val COPY_BUFFER = 1 shl 20

/** One platform's cut of a fat jar that holds every platform: which entries stay, and what two of them then say. */
class PlatformCut(private val platform: String) {
    private val others = IsolatePlatforms.every - platform

    init {
        require(platform in IsolatePlatforms.every) { "no code-mode host is published for $platform" }
    }

    /** The folders that hold nothing but another platform's files. */
    private val dropped: List<String> = others.map { other -> "splice/codemode/native/$other/" }

    /** The entries whose text is cut: the jar's two reports of its own contents. */
    private val rewritten = setOf(BOM, LICENSES)

    /** Whether the entry [name] stays in this platform's jar. */
    fun keeps(name: String): Boolean = dropped.none { name.startsWith(it) }

    /** Writes [target] from [universal], which must hold every platform: a cut of a jar that lacks one proves nothing. */
    fun write(universal: File, target: File) {
        ZipFile(universal).use { source ->
            val missing = IsolatePlatforms.every.filter {
                source.getEntry("splice/codemode/native/$it/host.properties") == null
            }
            check(missing.isEmpty()) {
                "platform jar: $universal holds no native code-mode host for ${missing.joinToString()}; " +
                    "build it with -Psplice.allPlatforms=true"
            }
            val reports = PlatformReports(others.map { nativeHost(source, it) }.toSet())
            val absent = rewritten.filter { source.getEntry(it) == null }
            check(absent.isEmpty()) { "platform jar: $universal has no ${absent.joinToString()}" }
            target.parentFile.mkdirs()
            ZipOutputStream(target.outputStream().buffered(COPY_BUFFER)).use { out ->
                source.entries().asSequence().filter { keeps(it.name) }
                    .forEach { entry -> copy(source, entry, out, reports) }
            }
        }
    }

    /** Another platform's native host, as the reports name it: by the target its own manifest in [source] gives. */
    private fun nativeHost(source: ZipFile, other: String): String {
        val manifest = checkNotNull(source.getEntry("splice/codemode/native/$other/host.properties")) {
            "platform jar: no native code-mode host for $other to cut"
        }
        val target = Properties().apply { source.getInputStream(manifest).use(::load) }.getProperty("target")
        return "openai:codex-code-mode-host-$target"
    }

    /** What the entry [name], one of the two that are rewritten, says in this platform's jar. */
    private fun said(name: String, text: String, reports: PlatformReports): String = when (name) {
        BOM -> reports.bom(text)
        else -> reports.licenses(text)
    }

    /** One entry as it was: its name, its time and whether it is stored. Only a rewritten entry's bytes change. */
    private fun copy(source: ZipFile, entry: ZipEntry, out: ZipOutputStream, reports: PlatformReports) {
        val rewrite = entry.name in rewritten
        val stored = entry.method == ZipEntry.STORED && !rewrite
        val copied = ZipEntry(entry.name)
        copied.timeLocal = entry.timeLocal
        copied.method = if (stored) ZipEntry.STORED else ZipEntry.DEFLATED
        if (stored) {
            copied.size = entry.size
            copied.compressedSize = entry.compressedSize
            copied.crc = entry.crc
        }
        out.putNextEntry(copied)
        source.getInputStream(entry).use { input ->
            if (rewrite) {
                out.write(said(entry.name, input.readBytes().decodeToString(), reports).encodeToByteArray())
            } else {
                input.copyTo(out, COPY_BUFFER)
            }
        }
        out.closeEntry()
    }
}

/** Cuts one platform's jar from the fat jar of all four. */
abstract class PlatformJar : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val universal: RegularFileProperty

    @get:Input
    abstract val platform: Property<String>

    @get:OutputFile
    abstract val jar: RegularFileProperty

    @TaskAction
    fun cut() {
        PlatformCut(platform.get()).write(universal.get().asFile, jar.get().asFile)
    }
}
