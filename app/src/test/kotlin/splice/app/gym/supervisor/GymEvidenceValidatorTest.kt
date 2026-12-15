package splice.app.gym.supervisor

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.gym.protocol.EvidenceEofVerdict
import splice.app.gym.protocol.EvidenceLineVerdict
import splice.app.gym.protocol.GymEvidenceValidator
import splice.core.util.JsonScalars
import java.nio.file.Files
import java.nio.file.Path

class GymEvidenceValidatorTest {
    private val retry = fixture("native-429-retry")
    private val request = retry.first()
    private val upstream = retry[1]
    private val error = retry[2]
    private val terminal = retry.last()
    private val prefix = retry.dropLast(1)

    @Test
    fun `all three published JSONL examples validate without rewriting any line`() {
        for (name in listOf("native-429-retry", "native-failover", "transformed-429-retry")) {
            val lines = fixture(name)
            val validator = validator(lines.first())
            for (line in lines.dropLast(1)) assertEquals(EvidenceLineVerdict.Accepted, validator.accept(line))
            assertEquals(EvidenceLineVerdict.Terminal("complete"), validator.accept(lines.last()))
            assertEquals(EvidenceEofVerdict.Complete, validator.finishAtEof())
        }
    }

    @Test
    fun `only lost can account for dropped sends and it cannot understate observations`() {
        val gap = prefix.filterNot { it == upstream }
        reject(gap, terminal)
        val lost = terminal.replace("complete", "lost")
        val validator = after(gap)
        assertEquals(EvidenceLineVerdict.Terminal("lost"), validator.accept(lost))
        assertEquals(EvidenceEofVerdict.Incomplete("lost"), validator.finishAtEof())
        reject(gap, lost.replace("\"request_count\":2", "\"request_count\":1"))
        reject(gap, terminal.replace("complete", "interrupted"))
        val dropped = upstream.replace("\"seq\":2", "\"seq\":3")
            .replace("attempt\":1,\"transport", "attempt\":2,\"transport")
        assertEquals(EvidenceLineVerdict.Accepted, after(listOf(request)).accept(dropped))
        reject(listOf(request), dropped.replace("\"seq\":3", "\"seq\":2"))
    }

    @Test
    fun `a dropped start preserves lost coverage but cannot be counted as complete`() {
        val lost = terminal.replace("complete", "lost")
        for (gap in listOf(prefix.drop(1), prefix.drop(2))) {
            val validator = after(gap)
            assertEquals(EvidenceLineVerdict.Terminal("lost"), validator.accept(lost))
            assertEquals(EvidenceEofVerdict.Incomplete("lost"), validator.finishAtEof())
            reject(gap, terminal)
            reject(gap, lost.replace("\"request_count\":2", "\"request_count\":1"))
        }
    }

    @Test
    fun `a recovered request keeps its binding, ordered sends and single completion`() {
        reject(listOf(upstream), error.replace("\"decision\":1", "\"decision\":2"))
        val repeated = upstream.replace("\"seq\":2", "\"seq\":3").replace("000000000131", "000000000139")
        reject(listOf(upstream), repeated)
        val duplicate = error.replace("\"seq\":3", "\"seq\":4").replace("000000000132", "000000000139")
        reject(listOf(upstream, error), duplicate)
        reject(listOf(error), duplicate)
    }

    @Test
    fun `a missing start requires a sequence gap and valid request identifiers`() {
        reject(emptyList(), upstream.replace("\"seq\":2", "\"seq\":1"))
        reject(emptyList(), error.replace("\"seq\":3", "\"seq\":1"))
        reject(emptyList(), upstream.replace("000000000111", "00000000011A"))
        reject(emptyList(), error.replace("000000000121", "00000000012A"))
        reject(emptyList(), upstream.replace("\"decision\":1", "\"decision\":4097"))
        reject(emptyList(), error.replace("\"attempt\":1", "\"attempt\":5"))
    }

    @Test
    fun `identity, sequence and totals belong to this exact stream`() {
        reject(emptyList(), request.replace("000000000103", "000000000999"))
        reject(listOf(request), upstream.replace("000000000131", "000000000130"))
        reject(listOf(request), upstream.replace("\"seq\":2", "\"seq\":1"))
        reject(listOf(request), upstream.replace("000000000121", "000000000129"))
        reject(prefix, terminal.replace("\"last_seq\":7", "\"last_seq\":6"))
        reject(prefix, terminal.replace("\"turn_count\":2", "\"turn_count\":1"))
        reject(prefix, terminal.replace("\"upstream_count\":2", "\"upstream_count\":3"))
        reject(listOf(request), request.replace("\"seq\":1", "\"seq\":2").replace("000000000130", "000000000199"))
    }

    @Test
    fun `nullable fields are mandatory and measurements cannot be fabricated`() {
        val ok = prefix.last()
        reject(prefix.dropLast(1), ok.replace("\"cacheRead\":3", "\"cacheRead\":9"))
        reject(prefix.dropLast(1), ok.replace("\"ok\"", "\"error\""))
        reject(prefix.dropLast(1), ok.replace("\"input\":8", "\"input\":9007199254740992"))
        reject(listOf(request), upstream.replace("http", "ws"))
        reject(listOf(request), upstream.replace(",\"status\":429", ""))
        reject(listOf(request, upstream), error.replace(",\"usage\":null", ""))
        reject(emptyList(), request.dropLast(1) + ""","prompt":"not allowed"}""")
        reject(emptyList(), request.dropLast(1) + ""","seq":1}""")
    }

    @Test
    fun `EOF is not a terminal and records after a terminal invalidate the stream`() {
        assertEquals(EvidenceEofVerdict.MissingTerminal, after(prefix).finishAtEof())
        val sealed = after(prefix)
        assertEquals(EvidenceLineVerdict.Terminal("complete"), sealed.accept(terminal))
        assertTrue(sealed.accept(request) is EvidenceLineVerdict.Invalid)
        assertTrue(sealed.finishAtEof() is EvidenceEofVerdict.Failed)
        for (coverage in listOf("interrupted", "revoked")) {
            val partial = after(prefix)
            assertEquals(EvidenceLineVerdict.Terminal(coverage), partial.accept(terminal.replace("complete", coverage)))
            assertEquals(EvidenceEofVerdict.Incomplete(coverage), partial.finishAtEof())
        }
    }

    @Test
    fun `unsupported is a single empty terminal only for a declared probe`() {
        val line = terminal.replace("complete", "unsupported").replace("seq\":7", "seq\":1")
            .replace("_count\":2", "_count\":0")
        val probe = validator(request, true)
        assertEquals(EvidenceLineVerdict.Terminal("unsupported"), probe.accept(line))
        assertEquals(EvidenceEofVerdict.Unsupported, probe.finishAtEof())
        val unexpected = validator(request)
        assertEquals(EvidenceLineVerdict.Terminal("unsupported"), unexpected.accept(line))
        assertEquals(EvidenceEofVerdict.Incomplete("unsupported"), unexpected.finishAtEof())
        for (bad in listOf(request, line.replace("unsupported", "complete"), line.replace("count\":0", "count\":1"))) {
            assertTrue(validator(request, true).accept(bad) is EvidenceLineVerdict.Invalid)
        }
    }

    private fun fixture(name: String): List<String> {
        val dir = Path.of("docs/specs/fixtures")
        val base = if (Files.isDirectory(dir)) dir else Path.of("..").resolve(dir)
        return Files.readAllLines(base.resolve("splice.gym-requests.v1.$name.synthetic.jsonl"))
    }

    private fun validator(first: String, unsupported: Boolean = false): GymEvidenceValidator {
        val row = requireNotNull(JsonScalars.strictObjectOrNull(Json, first))
        return GymEvidenceValidator(
            JsonScalars.strIfString(row["run_id"]),
            JsonScalars.strIfString(row["episode_id"]),
            JsonScalars.strIfString(row["producer_epoch"]),
            unsupported,
        )
    }

    private fun after(lines: List<String>): GymEvidenceValidator {
        val validator = validator(request)
        for (line in lines) assertEquals(EvidenceLineVerdict.Accepted, validator.accept(line))
        return validator
    }

    private fun reject(lines: List<String>, invalid: String) {
        val validator = after(lines)
        assertTrue(validator.accept(invalid) is EvidenceLineVerdict.Invalid)
        assertTrue(validator.finishAtEof() is EvidenceEofVerdict.Failed)
    }
}
