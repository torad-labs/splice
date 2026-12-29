package splice.provider.codex.auth

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import splice.core.auth.RefreshAttempt
import splice.provider.codex.RefreshedTokens
import java.nio.file.Path
import java.util.Base64

/** An unsigned JWT that carries [payloadJson]. */
internal fun jwt(payloadJson: String): String {
    val enc = Base64.getUrlEncoder().withoutPadding()
    val header = enc.encodeToString("""{"alg":"none"}""".toByteArray())
    val payload = enc.encodeToString(payloadJson.toByteArray())
    return "$header.$payload.sig"
}

/** Codex logins over `.codex/auth.json` in a test's folder, and the background renewals they start. A test class holds
 *  one and calls [settle] after each test, before JUnit deletes the folder. */
internal class CodexLogin {
    private val prefetchJob = SupervisorJob()
    private val prefetchScope = CoroutineScope(prefetchJob + Dispatchers.Default)

    fun provider(
        tmp: Path,
        clock: () -> Long,
        refresh: suspend (String) -> RefreshAttempt<RefreshedTokens>,
    ): Pair<CodexAuthProvider, Path> {
        val authPath = tmp.resolve(".codex/auth.json")
        return CodexAuthProvider(
            authPath = authPath,
            authCacheMs = 60_000,
            clock = clock,
            nowIso = { "2026-07-16T00:00:00Z" },
            refreshCall = refresh,
            prefetchScope = prefetchScope,
        ) to authPath
    }

    suspend fun settle() {
        prefetchJob.children.toList().forEach { it.join() }
    }
}
