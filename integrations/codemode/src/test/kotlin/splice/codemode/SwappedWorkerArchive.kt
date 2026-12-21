// Test-only archive made from the same worker bytes as the module or packaged runtime suite.
package splice.codemode

import splice.core.util.HandledFailures
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

internal class SwappedWorkerArchive(root: Path, classpath: String, archiveName: String = "worker.jar") {
    val jar: Path = root.resolve(archiveName)
    val classpath: String

    init {
        val entries = classpath.split(File.pathSeparator).map(Path::of)
        val source = Path.of(CodeModeWorker::class.java.protectionDomain.codeSource.location.toURI())
        val archive = entries.singleOrNull()?.takeIf(Files::isRegularFile) ?: source.takeIf(Files::isRegularFile)
        if (archive != null) {
            // A pathname that an install can swap, over the bytes the daemon loaded. A hard link: swapping its pathname
            // leaves the shipped jar alone, as an install leaves the file a running daemon has open, and the JVM reads
            // the pathname as given (a symbolic link is resolved to the shipped jar's own path, so a swap would show
            // nothing). The packaged jar is some 490 MB, and a copy per test was most of what these tests did on a
            // busy machine; a copy is only for a temp folder on another filesystem, which cannot link.
            try {
                Files.createLink(jar, archive)
            } catch (failure: IOException) {
                HandledFailures.record("codemode.test.swappedWorkerArchiveLink", failure)
                Files.copy(archive, jar)
            }
            this.classpath = (listOf(jar) + entries.filterNot { it == archive })
                .joinToString(File.pathSeparator)
        } else {
            JarOutputStream(Files.newOutputStream(jar)).use { output ->
                Files.walk(source).use { files ->
                    files.filter(Files::isRegularFile).forEach { file ->
                        val name = source.relativize(file).toString().replace(File.separatorChar, '/')
                        output.putNextEntry(JarEntry(name))
                        Files.copy(file, output)
                        output.closeEntry()
                    }
                }
            }
            this.classpath = (listOf(jar) + entries.filterNot { it == source })
                .joinToString(File.pathSeparator)
        }
    }

    fun hash(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(path), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** An install of another build: the daemon's own classes, the worker's changed. The daemon's stamp hashes exactly
     *  [ReferenceArchiveStamp.entries], so those are the only entries a different build needs to differ in; copying every
     *  entry of the packaged jar through a deflater took 5 to 10 s and is no part of what a swap shows. */
    fun replaceWorkerClass() {
        val replacement = jar.resolveSibling("replacement.jar")
        JarFile(jar.toFile()).use { original ->
            JarOutputStream(Files.newOutputStream(replacement)).use { output ->
                ReferenceArchiveStamp.entries().forEach { copyEntry(original, it, output) }
            }
        }
        Files.move(replacement, jar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun copyEntry(original: JarFile, name: String, output: JarOutputStream) {
        output.putNextEntry(JarEntry(name))
        val entry = checkNotNull(original.getJarEntry(name)) { "the archive has no $name" }
        original.getInputStream(entry).use { it.copyTo(output) }
        if (name == "splice/codemode/CodeModeWorker.class") output.write(0)
        output.closeEntry()
    }

    fun replace() {
        val replacement = jar.resolveSibling("replacement.jar")
        Files.writeString(replacement, "a different installed build")
        Files.move(replacement, jar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
