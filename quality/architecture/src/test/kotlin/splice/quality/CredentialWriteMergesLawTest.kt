// NEW: SH-10's structural half — a provider that writes a credential file MERGES onto what is
// already there (ported from the sh_10_kimi/sh_10_muse wall pair, restructure PR 6 §2.7).
//
// WHY THIS EXISTS. KimiAuthProvider used to write a fixed six-key object over whatever was on disk,
// dropping every field kimi-cli and kimi-code store beside ours. The fix was a shared primitive —
// CredentialJson.mergedCredentialJson — so that "merge, never rewrite" is a property of the write
// rather than a habit three files independently remember and one already forgot.
//
// WHAT ACTUALLY PROVES IT is behavioural and stays where it is: KimiAuthProviderTest `refresh
// merges onto the on-disk file - foreign fields survive rotation - SH-10`, MuseAuthProviderTest
// `refresh mints in refresh mode and merges metadata without dropping credential fields`,
// MuseAuthProviderFixesTest `unknown mint-body fields drop while on-disk unknowns survive`,
// CodexAuthTest `single-flight refresh preserves other fields, writes 0600, one refresh call`, and
// GrokAccountMetadataTest `refresh preserves labeled metadata`. Each writes a foreign field, runs a
// refresh, and reads the file back. That is strictly stronger than what the wall did: the wall
// traced the VALUE from the merge call through local variables and private forwards to the write,
// which proves the syntax is shaped right, while these prove the field is still on disk.
//
// WHAT THE TESTS CANNOT DO is notice a SECOND writer. A new file that calls the atomic write with a
// from-scratch object breaks nothing those tests exercise — they drive the provider they know
// about. The wall covered this with a hand-maintained map of every other atomic writer in the tree,
// which is the shape that goes stale the moment a file is renamed. This law inverts it: the
// denominator is every provider file that calls the write, found by sweeping, and each write in it must
// be handed a merged document (CredentialPayloads follows it back to the merge), or the file must say in
// its own source why it is not a credential write.
//
// A RENEWED credential is written for its provider by TokenRenewal and RetainedCredentialWrite, which write
// what they are given. Every caller of either is graded the same way, wherever it lives, Claude's folders in
// features/auth included.
//
// SCOPED TO integrations/providers/ AND integrations/oauth/. The atomic write is the tree's one
// credential-write primitive and about twenty files outside those two use it — config.json, teams.json,
// the key store, the usage ring, Claude Code's own materializer. None of them persists a PROVIDER
// credential, which is what SH-10 is about, and the wall listed them by name purely to exclude them.
// Excluding them by scope is the same exclusion with nothing to maintain. integrations/oauth/ was
// outside it on the premise that only a provider persists a provider credential, but a sign-in writes
// the same file a refresh does (LoginIo.persistIfSignedIn), often the vendor CLI's own, and it wrote
// it whole (V4-298). A direct credential write added outside both is not covered here.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal object CredentialWriteMerges {
    const val WRITE: String = "SecureFile.writeAtomic0600("
    const val PRIMITIVE_FILE: String = "core/src/main/kotlin/splice/core/auth/CredentialJson.kt"
    const val PRIMITIVE: String = "mergedCredentialJson"

    private val MERGE = Regex("merged[A-Za-z]*Json\\s*\\(")
    private val PROVIDER_FILE = Regex("^integrations/(providers/[^/]+|oauth)/src/main/.*\\.kt$")
    private val EXEMPT = Regex("//\\s*CREDENTIAL-WRITE-EXEMPT\\[(\\d{4}-\\d{2}-\\d{2})]:(.*)")

    /** Pure: repo-relative path -> source text. */
    fun audit(sources: Map<String, String>): List<String> {
        val problems = mutableListOf<String>()
        val primitive = sources[PRIMITIVE_FILE]
        if (primitive == null || !primitive.contains("fun $PRIMITIVE")) {
            problems += "$PRIMITIVE_FILE no longer declares $PRIMITIVE — merge-never-rewrite is a property of " +
                "the shared primitive, and without it every provider below is graded against nothing"
        }
        val payloads = CredentialPayloads(sources)
        val writers = sources.keys.sorted()
            .associateWith { payloads.writes(it, direct = PROVIDER_FILE.matches(it)) }
            .filterValues { it.isNotEmpty() }
        if (writers.isEmpty()) {
            problems += "no file under integrations/providers/ or integrations/oauth/ calls $WRITE — the credential " +
                "writers are this law's " +
                "denominator, so an empty sweep means the extractor or the project map broke, not that the " +
                "tree complies"
        }
        writers.forEach { (rel, writes) ->
            problems += dispositionProblems(rel, sources.getValue(rel)) {
                writes.filterNot { payloads.merged(rel, it.document) }.map { it.line }
            }
        }
        return problems
    }

    /** [unmerged]: the lines of the writes whose document is not merged, asked only where no exemption stands. */
    private fun dispositionProblems(rel: String, raw: String, unmerged: () -> List<Int>): List<String> {
        val merges = MERGE.containsMatchIn(KotlinText.stripComments(raw))
        val exempt = EXEMPT.find(raw)
        val reason = exempt?.groupValues?.get(2)?.trim().orEmpty()
        return when {
            merges && exempt != null -> listOf(
                "$rel both merges and claims CREDENTIAL-WRITE-EXEMPT — one disposition per writer, or a reader " +
                    "cannot tell whether this file persists a credential",
            )
            exempt != null && reason.isEmpty() -> listOf(
                "$rel carries a CREDENTIAL-WRITE-EXEMPT marker with no reason — a blank reason is an absence " +
                    "wearing a label; name the file it writes and why losing a foreign field there is not a " +
                    "credential loss",
            )
            exempt != null -> emptyList()
            else -> unmerged().map { line ->
                "$rel:$line writes a credential document that is not merged onto what is on disk. A " +
                    "from-scratch object written over a provider's credential file drops every field the vendor's " +
                    "own CLI stores beside ours — the 2026-08-07 kimi defect. Build the object with $PRIMITIVE " +
                    "(or the provider's merged*Json), or write `// CREDENTIAL-WRITE-EXEMPT[yyyy-mm-dd]: <reason>` " +
                    "saying what this file writes instead"
            }
        }
    }
}

class CredentialWriteMergesLawTest {
    private val map = ProjectMap.fromSystemProperties()

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `every provider credential write merges onto the file on disk - SH-10`() {
        val sources = KotlinText.kotlinFiles(map).associate { file -> KotlinText.rel(map, file) to file.readText() }
        val problems = CredentialWriteMerges.audit(sources)
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "CREDENTIAL WRITES MERGE (SH-10) violated:\n  - ")
        }
    }

    @Test
    fun `a writer that rewrites from scratch, or has no valid disposition, is reported`() {
        // [problem count] for each writer file; V4-298: the sign-in module is swept like a provider.
        mapOf(
            corpus(NEW to REWRITES) to 1,
            corpus(SIGN_IN to REWRITES) to 1,
            corpus(NEW to MERGES) to 0,
            corpus(NEW to EXEMPTED) to 0,
            corpus(NEW to BLANK) to 1,
            corpus(NEW to BOTH) to 1,
            corpus(NEW to MERGE_IN_PROSE) to 1,
            corpus(NEW to WRITE_IN_PROSE) to 0,
            // One merge in a file says nothing for its other writes: each document is followed on its own.
            corpus(NEW to MERGES + REWRITES) to 1,
            corpus(NEW to MERGE_BESIDE) to 1,
            corpus(NEW to forwarded("mergedCredentialJson(onDisk, fresh)")) to 0,
            corpus(NEW to forwarded("newAuthJson(tokens)")) to 1,
            // A renewed document written through a wrapper is the same write, in a provider or out of it.
            corpus(NEW to renewed("TokenRenewal", "persist", "mergedAuthJson(raw, tokens)")) to 0,
            corpus(NEW to renewed("TokenRenewal", "persist", "newAuthJson(tokens)")) to 1,
            corpus(NEW to renewed("RetainedCredentialWrite", "write", "newAuthJson(tokens)")) to 1,
            corpus(NEW to retained("mergedAuthJson(raw, tokens).toString(), over")) to 0,
            corpus(NEW to retained("newAuthJson(tokens).toString(), identity(mergedAuthJson(a, b))")) to 1,
            corpus(NEW to retained("over = prior, document = mergedAuthJson(raw, tokens).toString()")) to 0,
            corpus(NEW to "SecureFile.writeAtomic0600(content = mergedAuthJson(a, b), path = file)") to 0,
            corpus(NEW to "SecureFile.writeAtomic0600(content = newAuthJson(tokens), path = file)") to 1,
            corpus(OUTSIDE to renewed("TokenRenewal", "persist", "newAuthJson(tokens)")) to 1,
            corpus(WRAPPER to wrapper("document")) to 0,
            corpus(WRAPPER to wrapper("\"{}\"")) to 1,
        ).forEach { (sources, count) -> assertEquals(count, CredentialWriteMerges.audit(sources).size, "$sources") }
    }

    @Test
    fun `the law refuses on an empty sweep and on a missing primitive`() {
        val noWriters = mapOf(CredentialWriteMerges.PRIMITIVE_FILE to PRIMITIVE, NEW to WRITE_IN_PROSE)
        assertEquals(1, CredentialWriteMerges.audit(noWriters).size)
        assertEquals(1, CredentialWriteMerges.audit(mapOf(NEW to MERGES)).size)
    }

    // The corpus always carries one compliant writer at a DIFFERENT path from the case under test,
    // so a case whose file turns out not to be a writer cannot empty the denominator and trip the
    // refusal instead of the rule it is grading. That refusal is exercised on its own below.
    private fun corpus(vararg files: Pair<String, String>): Map<String, String> =
        mapOf(
            CredentialWriteMerges.PRIMITIVE_FILE to PRIMITIVE,
            BASE to MERGES,
        ) + files.toMap()

    /** A document built by a private helper, which hands it to another that writes it. */
    private fun forwarded(document: String): String =
        """
        internal class NewPersistence {
            fun keep(path: Path) { store(path, built(path)) }
            private fun store(path: Path, content: String) { SecureFile.writeAtomic0600(path, content) }
            private fun built(path: Path): String? {
                val document = $document
                if (document.isEmpty()) return null
                return json.encodeToString(document)
            }
        }
        """.trimIndent()

    private fun renewed(type: String, method: String, document: String): String =
        "internal class NewAuth(private val kept: $type) {\n    fun keep() { kept.$method($document.toString()) }\n}\n"

    private fun retained(arguments: String): String =
        "class Writer(private val kept: RetainedCredentialWrite) { fun keep() { kept.write($arguments) } }"

    private fun wrapper(written: String): String =
        "class RetainedCredentialWrite(private val path: Path) {\n" +
            "    fun write(document: String) { SecureFile.writeAtomic0600(path, $written) }\n}\n"

    private companion object {
        const val OUTSIDE = "features/auth/src/main/kotlin/splice/auth/new/NewFolderAuth.kt"
        const val WRAPPER =
            "integrations/upstream/src/main/kotlin/splice/upstream/credentials/RetainedCredentialWrite.kt"
        const val MERGE_BESIDE =
            "val old = mergedCredentialJson(a, b)\nSecureFile.writeAtomic0600(path, \"{}\")\n"
        const val NEW = "integrations/providers/new/src/main/kotlin/splice/provider/new/NewPersistence.kt"
        const val BASE = "integrations/providers/base/src/main/kotlin/splice/provider/base/BasePersistence.kt"
        const val SIGN_IN = "integrations/oauth/src/main/kotlin/splice/oauth/NewSignIn.kt"
        const val PRIMITIVE = "public fun mergedCredentialJson(onDisk: JsonObject?, replacements: JsonObject)\n"
        const val REWRITES = "SecureFile.writeAtomic0600(path, newAuthJson(tokens).toString())\n"
        const val MERGES =
            "val merged = CredentialJson.mergedCredentialJson(onDisk, fresh)\nSecureFile.writeAtomic0600(p, merged)\n"
        const val EXEMPTED =
            "// CREDENTIAL-WRITE-EXEMPT[2026-09-21]: device identity, never a credential\n" +
                "SecureFile.writeAtomic0600(path, id)\n"
        const val BLANK = "// CREDENTIAL-WRITE-EXEMPT[2026-09-21]:  \nSecureFile.writeAtomic0600(path, id)\n"
        const val BOTH =
            "// CREDENTIAL-WRITE-EXEMPT[2026-09-21]: none\nval m = mergedCredentialJson(a, b)\n" +
                "SecureFile.writeAtomic0600(p, m)\n"
        const val MERGE_IN_PROSE =
            "// built with mergedCredentialJson(onDisk, fresh)\nSecureFile.writeAtomic0600(p, rebuilt)\n"
        const val WRITE_IN_PROSE = "// the result goes through SecureFile.writeAtomic0600(path, text)\nval x = 1\n"
    }
}
