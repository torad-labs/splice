package splice.lifecycle.gym

/** One exclusive evidence sink. Call sync before close to observe any durability error. */
public interface GymEvidenceFile : AutoCloseable {
    /** Write one UTF-8 record with one trailing LF. Embedded line breaks are refused. */
    public fun writeLine(line: String): GymFileWriteResult
    public fun sync(): GymFileWriteResult
}

public sealed class GymFileWriteResult {
    public data object Success : GymFileWriteResult()
    public data class Failed(public val errno: Int) : GymFileWriteResult()
}

internal class LinuxGymEvidenceFile(private var fd: Int) : GymEvidenceFile {
    @Synchronized
    override fun writeLine(line: String): GymFileWriteResult {
        if ('\n' in line || '\r' in line) return GymFileWriteResult.Failed(EINVAL)
        val bytes = (line + "\n").encodeToByteArray()
        return result(GymPosixNative.writeAllFd(fd, bytes, bytes.size))
    }

    @Synchronized
    override fun sync(): GymFileWriteResult = result(GymPosixNative.fsyncFd(fd))

    @Synchronized
    override fun close() {
        GymPosixNative.closeFd(fd)
        fd = -1
    }

    private fun result(rc: Int): GymFileWriteResult =
        if (rc == 0) GymFileWriteResult.Success else GymFileWriteResult.Failed(-rc)
}
