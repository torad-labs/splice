// Architecture law: one broken provider, head, optional telemetry file, or transient local runtime
// mismatch must NEVER crash daemon startup or block boot.
//
// WHY THIS EXISTS. On 2026-12-18 a single local vLLM server serving --max-model-len 10240 against a
// splice.toml declaring context_window = 32768 threw IllegalStateException from ChatArm during
// gateway provider assembly. ServedProviderAssembly.open() wrapped serve() in runCatchingCancellable
// (which does not catch IllegalStateException), crashing Daemon.start() 14 times in a loop and
// piling 1,400+ connections on systemd's control socket. Simultaneously, ConfigFindings.read()
// treated live local-runtime probes (LocalRowFindings) as boot-refusing config errors.
//
// This law pins the structural invariants so neither regression can re-enter the codebase.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

internal object ProviderBootIsolation {
    const val SERVED_ASSEMBLY = "splice/app/head/ServedProviderAssembly.kt"
    const val DAEMON_BOUNDARY = "splice/app/DaemonBoundary.kt"
    const val CHAT_ARM = "splice/app/provider/ChatArm.kt"
    const val DAEMON = "splice/app/Daemon.kt"
    const val METRICS_KEY = "splice/app/control/perf/MetricsKey.kt"
    const val CONFIG_FINDINGS = "splice/topology/ConfigFindings.kt"
    private val THROW_PATTERNS = listOf("error(", "throw ", "check(")

    fun auditServedAssembly(source: String?, rel: String): List<String> {
        if (source == null) return listOf("$rel: missing")
        val code = KotlinText.stripComments(source)
        return buildList {
            if ("runCatchingBestEffort" !in code) {
                add("$rel: open() must isolate each provider with Cancellables.runCatchingBestEffort")
            }
            if ("runCatchingCancellable" in code) {
                add(
                    "$rel: runCatchingCancellable lets IllegalStateException and other runtime errors escape " +
                        "and crash Daemon.start(); use Cancellables.runCatchingBestEffort",
                )
            }
        }
    }

    fun auditDaemonBoundary(source: String?, rel: String): List<String> {
        if (source == null) return listOf("$rel: missing")
        val code = KotlinText.stripComments(source)
        val fn = sliceFunction(code, "fun <T> runCatchingDaemonBoundary(")
            ?: return listOf("$rel: runCatchingDaemonBoundary not found")
        return buildList {
            if ("Cancellables.runCatchingBestEffort" !in fn) {
                add(
                    "$rel: runCatchingDaemonBoundary must delegate to Cancellables.runCatchingBestEffort so " +
                        "no non-Error, non-CancellationException failure can escape head assembly",
                )
            }
        }
    }

    fun auditChatArm(source: String?, rel: String): List<String> {
        if (source == null) return listOf("$rel: missing")
        val code = KotlinText.stripComments(source)
        return buildList {
            if ("refuseContradictedRows" in code) {
                add("$rel: local runtime mismatches must be logged and window-capped, never refused with error()")
            }
            val fn = sliceFunction(code, "fun reportLocalRuntime(")
            if (fn == null) {
                add("$rel: reportLocalRuntime not found")
            } else if (THROW_PATTERNS.any { it in fn }) {
                add("$rel: reportLocalRuntime must never throw on a local runtime mismatch")
            }
        }
    }

    fun auditConfigFindings(source: String?, rel: String): List<String> {
        if (source == null) return listOf("$rel: missing")
        val code = KotlinText.stripComments(source)
        val fn = sliceFunction(code, "public fun read(")
            ?: return listOf("$rel: ConfigFindings.read not found")
        return buildList {
            if (Regex("""return\s+refused\([^)]*\+\s*local\b""").containsMatchIn(fn)) {
                add(
                    "$rel: LocalRowFindings (`local`) must be boot warnings, never boot-refusing findings — " +
                        "a transient local server's state must not block daemon startup",
                )
            }
        }
    }

    fun auditDaemonTelemetryWrite(daemonSource: String?, metricsKeySource: String?, rel: String): List<String> {
        if (daemonSource == null) return listOf("$rel: missing")
        val daemonCode = KotlinText.stripComments(daemonSource)
        val fn = sliceFunction(daemonCode, "public suspend fun start(")
            ?: return listOf("$rel: Daemon.start not found")
        val metricsCode = metricsKeySource?.let(KotlinText::stripComments).orEmpty()
        return buildList {
            val inlineGuarded = Regex("""runCatchingBestEffort\s*\{\s*MetricsKey\(""").containsMatchIn(fn)
            val helperGuarded = "writeCredentials(" in fn &&
                "runCatchingBestEffort" in sliceFunction(metricsCode, "fun writeCredentials(").orEmpty()
            val guarded = inlineGuarded || helperGuarded
            if ("MetricsKey(" in fn && !guarded) {
                add(
                    "$rel: optional MetricsKey.credentialsFile write in Daemon.start() must be isolated with " +
                        "runCatchingBestEffort",
                )
            }
        }
    }

    private fun sliceFunction(code: String, marker: String): String? {
        val start = code.indexOf(marker)
        if (start < 0) return null
        val brace = code.indexOf('{', start)
        val eq = code.indexOf('=', start)
        val exprLimit = if (brace >= 0) brace else Int.MAX_VALUE
        return when {
            eq in 0 until exprLimit -> sliceExpressionBody(code, start, eq)
            brace >= 0 -> sliceBracedBody(code, start, brace)
            else -> null
        }
    }

    private fun sliceExpressionBody(code: String, start: Int, eq: Int): String {
        val nl = code.indexOf("\n\n", eq)
        return code.substring(start, if (nl >= 0) nl else code.length)
    }

    private fun sliceBracedBody(code: String, start: Int, brace: Int): String {
        var depth = 0
        var end = code.length
        for (i in brace until code.length) {
            if (code[i] == '{') depth++
            if (code[i] == '}' && --depth == 0) {
                end = i + 1
                break
            }
        }
        return code.substring(start, end)
    }
}

class ProviderBootIsolationLawTest {
    private val map = ProjectMap.fromSystemProperties()

    @Test
    fun `ServedProviderAssembly isolates every provider with runCatchingBestEffort`() {
        val file = File(map.mainSources(":app"), ProviderBootIsolation.SERVED_ASSEMBLY)
        val problems = ProviderBootIsolation.auditServedAssembly(
            file.takeIf { it.isFile }?.readText(),
            KotlinText.rel(map, file),
        )
        assertEquals(emptyList<String>(), problems, problems.joinToString("\n"))
    }

    @Test
    fun `DaemonBoundary delegates to runCatchingBestEffort`() {
        val file = File(map.mainSources(":app"), ProviderBootIsolation.DAEMON_BOUNDARY)
        val problems = ProviderBootIsolation.auditDaemonBoundary(
            file.takeIf { it.isFile }?.readText(),
            KotlinText.rel(map, file),
        )
        assertEquals(emptyList<String>(), problems, problems.joinToString("\n"))
    }

    @Test
    fun `ChatArm never throws on local runtime mismatches`() {
        val file = File(map.mainSources(":app"), ProviderBootIsolation.CHAT_ARM)
        val problems = ProviderBootIsolation.auditChatArm(
            file.takeIf { it.isFile }?.readText(),
            KotlinText.rel(map, file),
        )
        assertEquals(emptyList<String>(), problems, problems.joinToString("\n"))
    }

    @Test
    fun `ConfigFindings reports LocalRowFindings as warnings rather than boot refusals`() {
        val file = File(map.mainSources(":integrations-topology"), ProviderBootIsolation.CONFIG_FINDINGS)
        val problems = ProviderBootIsolation.auditConfigFindings(
            file.takeIf { it.isFile }?.readText(),
            KotlinText.rel(map, file),
        )
        assertEquals(emptyList<String>(), problems, problems.joinToString("\n"))
    }

    @Test
    fun `Daemon isolates optional Prometheus metrics key write at boot`() {
        val daemon = File(map.mainSources(":app"), ProviderBootIsolation.DAEMON)
        val metrics = File(map.mainSources(":app"), ProviderBootIsolation.METRICS_KEY)
        val problems = ProviderBootIsolation.auditDaemonTelemetryWrite(
            daemon.takeIf { it.isFile }?.readText(),
            metrics.takeIf { it.isFile }?.readText(),
            KotlinText.rel(map, daemon),
        )
        assertEquals(emptyList<String>(), problems, problems.joinToString("\n"))
    }

    @Test
    fun `the law rejects regressions in each guarded file`() {
        assertEquals(
            2,
            ProviderBootIsolation.auditServedAssembly("fun open() { runCatchingCancellable { serve() } }", "S.kt").size,
        )
        assertEquals(
            1,
            ProviderBootIsolation.auditDaemonBoundary(
                "internal inline fun <T> runCatchingDaemonBoundary(block: () -> T): Result<T> = " +
                    "try { Result.success(block()) } catch (e: IOException) { Result.failure(e) }",
                "D.kt",
            ).size,
        )
        assertEquals(
            1,
            ProviderBootIsolation.auditChatArm(
                "private fun reportLocalRuntime(ctx: ProviderBuild) { error(\"refused\") }",
                "C.kt",
            ).size,
        )
        assertEquals(
            1,
            ProviderBootIsolation.auditConfigFindings(
                "public fun read(): ConfigRead { return refused(checks + local + elsewhere, ready, warnings) }",
                "F.kt",
            ).size,
        )
        assertEquals(
            1,
            ProviderBootIsolation.auditDaemonTelemetryWrite(
                "public suspend fun start() { if (on) MetricsKey(mgmtKey).credentialsFile(statePaths) }",
                "",
                "Daemon.kt",
            ).size,
        )
    }
}
