package splice.app.gym.supervisor

import splice.app.gym.protocol.EvidenceEofVerdict
import splice.app.gym.protocol.EvidenceLineVerdict
import splice.app.gym.protocol.GymEvidenceValidator
import splice.daemonclient.http.GymEnrollReceipt
import splice.daemonclient.http.GymEventStream
import splice.daemonclient.http.GymStreamChunk

internal class GymEvidenceReader(private val io: GymRunIo, receipt: GymEnrollReceipt) {
    private val validator = GymEvidenceValidator(
        receipt.runId,
        receipt.episodeId,
        receipt.producerEpoch,
        expectUnsupported = !receipt.supported,
        toolPolicyDigest = receipt.toolPolicyDigest,
    )

    suspend fun drain(stream: GymEventStream): EvidenceEofVerdict? = stream.use {
        var chunk = stream.readNextLine()
        while (chunk is GymStreamChunk.Line) {
            // On withdrawal continue consuming through the daemon's writer fence, without exporting another line.
            if (!io.aborted) accept(chunk)
            chunk = stream.readNextLine()
        }
        if (io.aborted) null else end(chunk)
    }

    private suspend fun accept(line: GymStreamChunk.Line) {
        when (validator.accept(line.textWithoutLf)) {
            is EvidenceLineVerdict.Invalid -> io.abort("evidence_invalid")
            EvidenceLineVerdict.Accepted, is EvidenceLineVerdict.Terminal -> io.append(line.textWithoutLf)
        }
    }

    private fun end(chunk: GymStreamChunk): EvidenceEofVerdict? {
        if (chunk != GymStreamChunk.Eof) {
            io.abort(if (chunk is GymStreamChunk.IoError) "stream_io_error" else "stream_protocol_error")
            return null
        }
        val verdict = validator.finishAtEof()
        if (verdict is EvidenceEofVerdict.Failed || verdict == EvidenceEofVerdict.MissingTerminal) {
            io.abort("stream_eof_without_terminal")
        }
        return verdict
    }
}
