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

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

internal object ProviderBootIsolation {
    const val SERVED_ASSEMBLY = "splice/app/head/ServedProviderAssembly.kt"
    const val DAEMON_BOUNDARY = "splice/app/DaemonBoundary.kt"
    const val CHAT_ARM = "splice/app/provider/ChatArm.kt"
    const val DAEMON = "splice/app/Daemon.kt"
    const val METRICS_KEY = "splice/app/control/perf/MetricsKey.kt"
    val READS = listOf("splice/topology/ConfigFindings.kt", "splice/topology/StartConfig.kt")
    private const val ISOLATOR = "runCatchingBestEffort"
    private const val HELPER_WRITE = "writeCredentials"
    private const val DIRECT_WRITE = "credentialsFile"
    private val THROW_PATTERNS = listOf("error(", "throw ", "check(")

    fun auditServedAssembly(source: String?, rel: String): List<String> {
        if (source == null) return listOf("$rel: missing")
        val code = KotlinText.stripComments(source)
        val served = calls(KotlinSyntax.parse(rel, source), "serve")
        return buildList {
            if (served.isEmpty() || !served.all(::isolated)) {
                add("$rel: open() must isolate each provider's serve() with Cancellables.runCatchingBestEffort")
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
        val fn = function(source, rel, "runCatchingDaemonBoundary")?.let(::codeOf)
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
            val fn = function(source, rel, "reportLocalRuntime")?.let(::codeOf)
            if (fn == null) {
                add("$rel: reportLocalRuntime not found")
            } else if (THROW_PATTERNS.any { it in fn }) {
                add("$rel: reportLocalRuntime must never throw on a local runtime mismatch")
            }
        }
    }

    /** [runtimes] may reach the warnings and nothing else in a read of splice.toml, whichever read it is. */
    fun auditConfigFindings(source: String?, rel: String): List<String> {
        if (source == null) return listOf("$rel: missing")
        val body = function(source, rel, "read")?.bodyExpression?.let(::codeOf)
            ?: return listOf("$rel: read not found")
        val asked = Regex("""\bruntimes\b""").findAll(body).count()
        val warned = Regex("""\.warnings\([^)]*\bruntimes\b""").findAll(body).count()
        return buildList {
            if (warned == 0 || asked != warned) {
                add(
                    "$rel: LocalRowFindings (`runtimes`) must only reach the start's warnings: a transient local " +
                        "server's state must neither block a start nor take a part out of it",
                )
            }
        }
    }

    fun auditDaemonTelemetryWrite(daemonSource: String?, metricsKeySource: String?, rel: String): List<String> {
        if (daemonSource == null) return listOf("$rel: missing")
        val start = function(daemonSource, rel, "start") ?: return listOf("$rel: Daemon.start not found")
        val helper = metricsKeySource?.let { function(it, METRICS_KEY, HELPER_WRITE) }
        val helperWrites = helper?.let { calls(it, DIRECT_WRITE) }.orEmpty()
        val helperIsolates = helperWrites.isNotEmpty() && helperWrites.all(::isolated)
        val exposed = metricsKeyUses(start).filterNot { use ->
            isolated(use) || (helperIsolates && use.calleeExpression?.text == HELPER_WRITE)
        }
        return exposed.map { use ->
            "$rel: optional metrics key use `${use.text}` in Daemon.start() must be isolated with $ISOLATOR"
        }
    }

    /** Each write of the key, whatever holds the key it is called on. A construction counts too, unless a write is
     *  called on it or a local holds it: those writes are here themselves. */
    private fun metricsKeyUses(start: KtNamedFunction): List<KtCallExpression> {
        val constructions = calls(start, "MetricsKey").filterNot { construction ->
            val called = (construction.parent as? KtDotQualifiedExpression)?.selectorExpression as? KtCallExpression
            construction.parent is KtProperty || called?.calleeExpression?.text in setOf(HELPER_WRITE, DIRECT_WRITE)
        }
        return constructions + calls(start, HELPER_WRITE) + calls(start, DIRECT_WRITE)
    }

    private fun function(source: String, rel: String, name: String): KtNamedFunction? =
        PsiTreeUtil.findChildrenOfType(KotlinSyntax.parse(rel, source), KtNamedFunction::class.java)
            .firstOrNull { it.name == name }

    private fun codeOf(node: PsiElement): String = KotlinText.stripComments(node.text)

    private fun calls(within: PsiElement, callee: String): List<KtCallExpression> =
        PsiTreeUtil.findChildrenOfType(within, KtCallExpression::class.java)
            .filter { it.calleeExpression?.text == callee }

    /** Whether [call] runs in a [ISOLATOR] lambda of its own. A loop or another lambda between the two would let one
     *  failure end the calls after it. */
    private fun isolated(call: KtCallExpression): Boolean {
        val scope = PsiTreeUtil.getParentOfType<PsiElement>(
            call,
            KtFunctionLiteral::class.java,
            KtLoopExpression::class.java,
            KtNamedFunction::class.java,
        )
        val lambda = (scope as? KtFunctionLiteral)?.parent as? KtLambdaExpression
        return lambda?.let(PsiValuePosition::enclosingCall)?.calleeExpression?.text == ISOLATOR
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
    fun `a read of splice toml reports LocalRowFindings as warnings and leaves nothing out over them`() {
        val problems = ProviderBootIsolation.READS.flatMap { read ->
            val file = File(map.mainSources(":integrations-topology"), read)
            ProviderBootIsolation.auditConfigFindings(
                file.takeIf { it.isFile }?.readText(),
                KotlinText.rel(map, file),
            )
        }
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
                "fun read(): StartRead { reading.leaveOut(runtimes.of(topology)); return served(checks) }",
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
        `isolating something else in the same file does not isolate a provider`()
        `reportLocalRuntime is read to its end, whatever its signature and spacing`()
        `every metrics key write in Daemon start is isolated on its own`()
    }

    private fun `isolating something else in the same file does not isolate a provider`() {
        val exposed = listOf(
            "fun open() { serve(p); runCatchingBestEffort { log() } }",
            "fun open() { runCatchingBestEffort { serve(p) }; serve(q) }",
            "fun open() { runCatchingBestEffort { routes.forEach { serve(it) } } }",
            "fun open() { runCatchingBestEffort { for (route in routes) serve(route) } }",
        )
        assertEquals(
            emptyList<String>(),
            exposed.filter { ProviderBootIsolation.auditServedAssembly(it, "S.kt").size != 1 },
            "each of these lets one provider's failure reach the others",
        )
        assertEquals(
            emptyList<String>(),
            ProviderBootIsolation.auditServedAssembly(
                "fun open() { routes.forEach { Cancellables.runCatchingBestEffort { serve(it) }.onFailure { } } }",
                "S.kt",
            ),
        )
    }

    private fun `reportLocalRuntime is read to its end, whatever its signature and spacing`() {
        val throwing = listOf(
            "fun reportLocalRuntime(x: Int = 1) {\n    log(x)\n\n    error(\"bad\")\n}",
            "fun reportLocalRuntime(x: Int) =\n    log(x) ?:\n\n    error(\"bad\")",
        )
        assertEquals(emptyList<String>(), throwing.filter { ProviderBootIsolation.auditChatArm(it, "C.kt").size != 1 })
        assertEquals(
            emptyList<String>(),
            ProviderBootIsolation.auditChatArm(
                "fun reportLocalRuntime(x: Int = 1) = log(x)\nfun refuse() { error(\"bad\") }",
                "C.kt",
            ),
            "the function after it is not its body",
        )
    }

    private fun `every metrics key write in Daemon start is isolated on its own`() {
        val unsafeHelper = "class MetricsKey { fun writeCredentials(p: P) { credentialsFile(p) } }"
        val safeHelper = unsafeHelper.replace("credentialsFile(p)", "runCatchingBestEffort { credentialsFile(p) }")
        val bare = "MetricsKey(k).credentialsFile(p)"
        val held = "val key = MetricsKey(k); key.writeCredentials(p)"
        fun problems(body: String, helper: String) =
            ProviderBootIsolation.auditDaemonTelemetryWrite("suspend fun start() { $body }", helper, "Daemon.kt").size

        assertEquals(0, problems("runCatchingBestEffort { $bare }", safeHelper), "an isolated write")
        assertEquals(1, problems("runCatchingBestEffort { $bare }; $bare", safeHelper), "the second write is bare")
        assertEquals(1, problems(held, unsafeHelper), "a write on a held key is a write")
        assertEquals(0, problems(held, safeHelper), "the helper isolates it")
    }
}
