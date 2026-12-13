package splice.app.provider.assembly

import splice.app.provider.LoginOwners
import splice.app.provider.NewLogin
import splice.app.provider.ProviderBuild
import splice.app.provider.WiredAccount
import splice.app.provider.WiredAccountCredential
import splice.app.provider.WiredAccountQuota
import splice.core.topology.AuthKind
import splice.core.util.HeadScopedLogs
import splice.core.util.LogSink
import splice.oauth.OAuthAccountFile
import splice.oauth.OAuthAccountFiles
import splice.topology.TopologyLoader
import splice.upstream.CredentialHeaders
import java.nio.file.Path

/** A login owns its rotating token across routes. Headers and discovery metadata belong to the route. */
internal class OAuthAccountWiring(
    private val kind: AuthKind.OAuth,
    private val log: LogSink,
    private val files: OAuthAccountFiles = OAuthAccountFiles(),
) {
    private val owners = LoginOwners()

    fun discover(ctx: ProviderBuild, primaryPath: Path = primaryFile(ctx)): List<Login> {
        val headLog = HeadScopedLogs.headScopedLog(ctx.key, log)
        return files.discover(kind, primaryPath, headLog).map { Login(it, headLog) }
    }

    fun primaryFile(ctx: ProviderBuild): Path =
        Path.of(TopologyLoader.expandHome(ctx.providerCfg.auth.loginFile ?: kind.authFile))

    inner class Login(private val file: OAuthAccountFile, val headLog: LogSink) {
        val path: Path get() = file.credentialFile
        val label: String get() = file.label
        val primary: Boolean get() = file.primary

        fun wire(extraHeaders: CredentialHeaders? = null, build: NewLogin): WiredAccount = WiredAccount(
            label = label,
            primary = primary,
            auth = owners.held(kind.wire, path, build),
            quota = WiredAccountQuota(file = file.quotaFile),
            credential = WiredAccountCredential(present = file.credentialPresent, refusal = file.refusal),
            extraHeaders = extraHeaders,
        )
    }
}
