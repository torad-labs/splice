package splice.usage.sources.observability

import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.SeekableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import java.util.concurrent.CopyOnWriteArrayList

/** What a [FaultyDisk] does where a healthy disk gives a test no hold. Every step gets the real file. */
internal open class DiskFaults {
    /** The file is open, and whoever opened it has not read or written it yet. */
    open fun opened(file: Path) = Unit

    /** The file is closed, and whoever closed it has not been told yet. */
    open fun closed(file: Path) = Unit

    /** The file is about to be locked. */
    open fun locking(file: Path) = Unit

    /** The next entry of [folder] is about to be read. */
    open fun listing(folder: Path) = Unit
}

/** Real folders and files behind paths of their own, which fail or change where [faults] says. */
internal class FaultyDisk(private val faults: DiskFaults) : FileSystemProvider() {
    val system: FileSystem = DiskSystem(this)

    /** The files opened and not closed since. */
    val openFiles: MutableList<Path> = CopyOnWriteArrayList()

    fun path(real: Path): Path = DiskPath(real, this)

    fun real(path: Path): Path = if (path is DiskPath) path.real else path

    override fun getScheme(): String = "faulty"

    override fun newFileSystem(uri: URI, env: MutableMap<String, *>): FileSystem = noUri()

    override fun getFileSystem(uri: URI): FileSystem = noUri()

    override fun getPath(uri: URI): Path = noUri()

    private fun noUri(): Nothing = throw UnsupportedOperationException("a faulty disk has no address")

    override fun newByteChannel(
        path: Path,
        options: MutableSet<out OpenOption>,
        vararg attrs: FileAttribute<*>,
    ): SeekableByteChannel = newFileChannel(path, options, *attrs)

    override fun newFileChannel(
        path: Path,
        options: MutableSet<out OpenOption>,
        vararg attrs: FileAttribute<*>,
    ): FileChannel {
        val file = real(path)
        val channel = FileChannel.open(file, options, *attrs)
        openFiles.add(file)
        faults.opened(file)
        return DiskChannel(file, channel, faults, openFiles)
    }

    override fun newDirectoryStream(
        dir: Path,
        filter: DirectoryStream.Filter<in Path>,
    ): DirectoryStream<Path> = DiskListing(this, real(dir), filter, faults)

    override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) {
        Files.createDirectory(real(dir), *attrs)
    }

    override fun delete(path: Path) {
        Files.delete(real(path))
    }

    override fun copy(source: Path, target: Path, vararg options: CopyOption) {
        Files.copy(real(source), real(target), *options)
    }

    override fun move(source: Path, target: Path, vararg options: CopyOption) {
        Files.move(real(source), real(target), *options)
    }

    override fun isSameFile(path: Path, path2: Path): Boolean = Files.isSameFile(real(path), real(path2))

    override fun isHidden(path: Path): Boolean = Files.isHidden(real(path))

    override fun getFileStore(path: Path): FileStore = Files.getFileStore(real(path))

    override fun checkAccess(path: Path, vararg modes: AccessMode) {
        val file = real(path)
        file.fileSystem.provider().checkAccess(file, *modes)
    }

    override fun <V : FileAttributeView> getFileAttributeView(
        path: Path,
        type: Class<V>,
        vararg options: LinkOption,
    ): V? = Files.getFileAttributeView(real(path), type, *options)

    override fun <A : BasicFileAttributes> readAttributes(
        path: Path,
        type: Class<A>,
        vararg options: LinkOption,
    ): A = Files.readAttributes(real(path), type, *options)

    override fun readAttributes(
        path: Path,
        attributes: String,
        vararg options: LinkOption,
    ): MutableMap<String, Any> = Files.readAttributes(real(path), attributes, *options)

    override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) {
        Files.setAttribute(real(path), attribute, value, *options)
    }
}

private class DiskPath(val real: Path, private val disk: FaultyDisk) : Path by real {
    private fun wrapped(path: Path?): Path? = path?.let(disk::path)

    override fun getFileSystem(): FileSystem = disk.system
    override fun getRoot(): Path? = wrapped(real.root)
    override fun getFileName(): Path? = wrapped(real.fileName)
    override fun getParent(): Path? = wrapped(real.parent)
    override fun getName(index: Int): Path = disk.path(real.getName(index))
    override fun subpath(beginIndex: Int, endIndex: Int): Path = disk.path(real.subpath(beginIndex, endIndex))
    override fun startsWith(other: Path): Boolean = real.startsWith(disk.real(other))
    override fun endsWith(other: Path): Boolean = real.endsWith(disk.real(other))
    override fun normalize(): Path = disk.path(real.normalize())
    override fun resolve(other: Path): Path = disk.path(real.resolve(disk.real(other)))
    override fun resolve(other: String): Path = disk.path(real.resolve(other))
    override fun resolveSibling(other: Path): Path = disk.path(real.resolveSibling(disk.real(other)))
    override fun resolveSibling(other: String): Path = disk.path(real.resolveSibling(other))
    override fun relativize(other: Path): Path = disk.path(real.relativize(disk.real(other)))
    override fun toAbsolutePath(): Path = disk.path(real.toAbsolutePath())
    override fun toRealPath(vararg options: LinkOption): Path = disk.path(real.toRealPath(*options))
    override fun compareTo(other: Path): Int = real.compareTo(disk.real(other))
    override fun equals(other: Any?): Boolean = other is DiskPath && real == other.real
    override fun hashCode(): Int = real.hashCode()
    override fun toString(): String = real.toString()
}

private class DiskSystem(private val disk: FaultyDisk) : FileSystem() {
    private val real: FileSystem = Path.of("").fileSystem

    override fun provider(): FileSystemProvider = disk
    override fun close() = Unit
    override fun isOpen(): Boolean = true
    override fun isReadOnly(): Boolean = false
    override fun getSeparator(): String = real.separator
    override fun getRootDirectories(): Iterable<Path> = real.rootDirectories.map(disk::path)
    override fun getFileStores(): Iterable<FileStore> = real.fileStores
    override fun supportedFileAttributeViews(): Set<String> = real.supportedFileAttributeViews()
    override fun getPath(first: String, vararg more: String): Path = disk.path(real.getPath(first, *more))
    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher {
        val matcher = real.getPathMatcher(syntaxAndPattern)
        return PathMatcher { matcher.matches(disk.real(it)) }
    }
    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = real.userPrincipalLookupService
    override fun newWatchService(): WatchService = real.newWatchService()
}

private class DiskListing(
    private val disk: FaultyDisk,
    private val folder: Path,
    filter: DirectoryStream.Filter<in Path>,
    private val faults: DiskFaults,
) : DirectoryStream<Path> {
    private val stream = Files.newDirectoryStream(folder) { filter.accept(disk.path(it)) }

    override fun iterator(): MutableIterator<Path> {
        val entries = stream.iterator()
        return object : MutableIterator<Path> {
            override fun hasNext(): Boolean = entries.hasNext()

            override fun next(): Path {
                try {
                    faults.listing(folder)
                } catch (failure: IOException) {
                    // What the JDK's own listing throws when the disk fails under it.
                    throw DirectoryIteratorException(failure)
                }
                return disk.path(entries.next())
            }

            override fun remove() = entries.remove()
        }
    }

    override fun close() = stream.close()
}

private class DiskChannel(
    private val file: Path,
    private val real: FileChannel,
    private val faults: DiskFaults,
    private val openFiles: MutableList<Path>,
) : FileChannel() {
    override fun read(dst: ByteBuffer): Int = real.read(dst)
    override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long = real.read(dsts, offset, length)
    override fun read(dst: ByteBuffer, position: Long): Int = real.read(dst, position)
    override fun write(src: ByteBuffer): Int = real.write(src)
    override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long = real.write(srcs, offset, length)
    override fun write(src: ByteBuffer, position: Long): Int = real.write(src, position)
    override fun position(): Long = real.position()
    override fun position(newPosition: Long): FileChannel = apply { real.position(newPosition) }
    override fun size(): Long = real.size()
    override fun truncate(size: Long): FileChannel = apply { real.truncate(size) }
    override fun force(metaData: Boolean) = real.force(metaData)
    override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long =
        real.transferTo(position, count, target)
    override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long =
        real.transferFrom(src, position, count)
    override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer = real.map(mode, position, size)
    override fun lock(position: Long, size: Long, shared: Boolean): FileLock = real.lock(position, size, shared)

    override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? {
        faults.locking(file)
        return real.tryLock(position, size, shared)
    }

    override fun implCloseChannel() {
        real.close()
        openFiles.remove(file)
        faults.closed(file)
    }
}
