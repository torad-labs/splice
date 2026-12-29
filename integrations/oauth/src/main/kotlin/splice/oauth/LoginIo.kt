// NEW: the two OS-touching primitives shared by every login flow (browser OAuth + device flow):
// openBrowser (best-effort, loopback-safe) and writeCredentialFile (atomic 0600 write, no
// world-readable window). Extracted verbatim from OAuthLoginFlow so DeviceLoginFlow reuses the
// exact same secure-write pattern instead of re-deriving it. Every operator-facing line goes out
// through [TerminalOutput] (LAYOUT-01); the terminal-and-install half is app's cli/auth/CliSignIn.kt.
package splice.oauth

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import kotlinx.serialization.json.JsonObject
import splice.core.auth.CredentialJson
import splice.core.json.SpliceJson
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import splice.upstream.credentials.CredentialLock
import splice.upstream.credentials.CredentialRefresh
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Set by the shared Gradle test task. Its presence means "you are inside the suite", and the
 *  system browser refuses rather than opening a window on the operator's desktop. A system PROPERTY
 *  rather than an env var: `System.getenv` is walled to core/config (kt-no-system-getenv), and a
 *  guard that exists only for the test JVM has no business on the layered config path anyway. */
private const val NO_SYSTEM_BROWSER = "splice.noSystemBrowser"

/** What [SystemBrowserOpener.host] reports when the authorize URL does not parse — the classification the
 *  parse failure is routed into, since the URL itself carries the PKCE challenge and never gets printed. */
private const val UNKNOWN_HOST = "unknown"

// why: the only schemes a login link may carry to the operating system's opener. A verification link can come from a
// provider's JSON, and a file:, smb: or custom scheme there would reach whatever handler the desktop has for it.
private val WEB_SCHEMES = setOf("http", "https")

/** Opens a login URL; tests record the request without starting an operating-system process. */
public fun interface BrowserOpener {
    public fun open(url: String): Boolean

    /** Opens [page], a file splice wrote on this machine for a browser to load, such as `splice console`'s owner-only
     *  launch page. Only the page's own address reaches the opener; what it carries stays in the file. A link from a
     *  provider never comes here: it goes to [open], which takes a web link alone. */
    public fun openPage(page: Path): Boolean = open(page.toUri().toString())
}

/** V4-132: the console's login-id/poll seam over [DeviceLoginFlow] and [OAuthLoginFlow] — what
 *  each flow reports the moment it has something externally visible to show (the device code and
 *  its verification link, or the OAuth authorize URL), so LoginSessions can answer
 *  GET /api/auth/{head}/login/{id} before the flow itself has finished. A NULL observer (every CLI
 *  call site) means "print to this terminal and open this desktop's browser", exactly as before;
 *  a non-null one means the flow is being watched off-request, so it reports through here instead.
 *  Public (not internal): it rides [DeviceLoginFlow.run]/[OAuthLoginFlow.run]'s own public
 *  signature, and explicit-API mode refuses a public function that exposes an internal type. */
public fun interface LoginObserver {
    public fun announced(detail: LoginAnnouncement)
}

/** One flow's externally-visible progress. [userCode]/[verificationUri] are the device flow's;
 *  [browserUrl] is the OAuth flow's — a flow fills only the pair it has. */
public data class LoginAnnouncement(
    public val userCode: String? = null,
    public val verificationUri: String? = null,
    public val browserUrl: String? = null,
)

/** The operator's desktop browser. Public: `splice console` opens its page through it as well. */
public class SystemBrowserOpener(private val output: TerminalOutput) : BrowserOpener {

    /** WALL (2026-09-16). A TEST must never launch the operator's browser. SetupCommandTest
     *  constructed SetupCommand without overriding its loginHead seam, so the wizard ran a REAL
     *  grok OAuth login on every `:app:test`: it opened accounts.x.ai in the operator's Chrome,
     *  bound the loopback callback port, and then blocked in awaitCode for a code that could never
     *  arrive. For a full day that read as the DAEMON re-prompting for sign-in — the operator saw a
     *  login page appear again and again with no turn behind it — and it was the build all along.
     *  The guard is set by the shared Gradle test task, so any future test reaching this path fails
     *  loudly and names itself instead of opening a window on someone's desktop. */
    override fun open(url: String): Boolean {
        refuseInTests(url)
        return linkCommand(url)?.let(::launch) ?: false
    }

    /** Oct 26, 2026: the page `splice console` wrote, by its file address. From Oct 19 it went through [open] and was
     *  refused with the provider links, so `splice console` opened nothing and printed the page's path. */
    override fun openPage(page: Path): Boolean {
        val url = page.toUri().toString()
        refuseInTests(url)
        return pageCommand(page)?.let(::launch) ?: false
    }

    /** What [open] hands this desktop's opener for [url]. The URL may come straight from a provider's JSON (a device
     *  flow's verification link), so only a web link gets a command; a file:, smb: or custom scheme from a hostile
     *  endpoint never reaches the operating system's handler. */
    internal fun linkCommand(url: String): List<String>? = if (webLink(url)) desktopCommand(url) else null

    /** What [openPage] hands this desktop's opener for [page]: the page's own file address, which splice built. */
    internal fun pageCommand(page: Path): List<String>? = desktopCommand(page.toUri().toString())

    /** `open` on a Mac, `xdg-open` on Linux and the other Unixes, and no command elsewhere. */
    private fun desktopCommand(url: String): List<String>? {
        val os = System.getProperty("os.name").lowercase()
        return when {
            os.contains("mac") -> listOf("open", url)
            os.contains("nux") || os.contains("nix") -> listOf("xdg-open", url)
            else -> null
        }
    }

    private fun refuseInTests(url: String) {
        if (System.getProperty(NO_SYSTEM_BROWSER) != null) {
            error(
                "a test reached the real system browser (host=${host(url)}); inject a BrowserOpener " +
                    "fake, or override the flow's login seam (SetupCommand.loginHead)",
            )
        }
    }

    /** Host only — an authorize URL carries the PKCE challenge and state, which never belong in a
     *  failure message or a log. */
    private fun host(url: String): String =
        Cancellables.runCatchingCancellable { java.net.URI.create(url).host }
            .fold(
                onSuccess = { it ?: UNKNOWN_HOST },
                onFailure = { failure ->
                    HandledFailures.record("oauth.login_io.parse_host", failure)
                    UNKNOWN_HOST
                },
            )

    /** True for an http or https link that names a host; a link that does not parse is not one. */
    private fun webLink(url: String): Boolean = Cancellables.runCatchingCancellable { java.net.URI.create(url) }
        .fold(
            onSuccess = { it.host != null && it.scheme?.lowercase() in WEB_SCHEMES },
            onFailure = { failure ->
                HandledFailures.record("oauth.login_io.parse_web_link", failure)
                false
            },
        )

    private fun launch(command: List<String>): Boolean = Cancellables.runCatchingCancellable {
        ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        true
    }.onFailure { failure ->
        HandledFailures.record("oauth.login_io.launch_browser", failure)
        output.line("splice: the browser did not open. Use the link below to sign in.")
    }.getOrDefault(false)
}

/** The shared login I/O primitives, held as a collaborator by each flow (Kotlin style law,
 *  2026-08-15): a helper used by several types is a small named class they construct, not a pair
 *  of free functions. */
internal class LoginIo(
    private val output: TerminalOutput,
    private val browser: BrowserOpener = SystemBrowserOpener(output),
) {

    private val loginJson = SpliceJson.ignoreUnknown

    /** Only an authored diagnosis crosses into the console. Extra CLI detail never enters a login record. */
    internal fun failed(
        account: OAuthLoginAccount?,
        reason: String,
        terminal: String = "splice: $reason",
        kind: OAuthLoginRefusal = OAuthLoginRefusal.NOT_COMPLETED,
    ) {
        account?.recordRefusal(reason, kind)
        output.line(terminal)
    }

    internal fun exchangeError(account: OAuthLoginAccount?, operation: String, failure: Throwable) {
        val network = failure is java.io.IOException
        val why = if (network) "could not reach the provider" else "could not read the provider's response"
        failed(
            account,
            "$operation: $why",
            "splice: $operation: ${SafeFailureText.render(failure)}",
            if (network) OAuthLoginRefusal.NETWORK else OAuthLoginRefusal.NOT_COMPLETED,
        )
    }

    /** Best-effort open of a URL in the operator's default browser; false when unsupported/failed. */
    internal fun openBrowser(url: String): Boolean = browser.open(url)

    // Write credentials atomically at 0600 — routes to the shared primitive. This file held the
    // canonical copy SecureFile was lifted from; delegating keeps a single source of truth.
    internal fun writeCredentialFile(path: Path, content: String) {
        SecureFile.writeAtomic0600(path, content)
    }

    /** DR-172: an HTTP 200 is not a sign-in, and this is the boundary that decides the message.
     *
     *  Both flows treated `isSuccess` as the whole test and wrote whatever the body produced. A
     *  token endpoint answering 200 with `{}` therefore had an EMPTY access token persisted at
     *  0600 under "signed in — credentials written to …", and the operator walked away believing
     *  they were authenticated while every later turn failed on a credential that was never
     *  issued. Kimi already refused exactly this input — kimiAuthJsonFromTokenResponse errors on a
     *  missing access_token, with a test pinning it — so the correct behaviour was established
     *  in-repo and two providers diverged from it.
     *
     *  The check lives here rather than in each provider's toAuthJson because BOTH login flows
     *  print the same sentence from the same collaborator; per-provider guards would have to be
     *  re-derived for the next provider and for the device flow, which had the identical shape.
     *
     *  Fail-closed on an unparseable body too: a credential file whose token we cannot read is not
     *  one to call a successful login. Nothing is written on refusal — the previous credential, if
     *  any, is left intact rather than replaced by a worthless one. */
    internal suspend fun persistIfSignedIn(
        path: Path,
        result: AuthJsonResult,
        account: OAuthLoginAccount? = null,
    ): Boolean {
        val signedIn = when (result) {
            is AuthJsonResult.Refused -> {
                failed(account, result.reason)
                null
            }
            is AuthJsonResult.Credential -> result.takeUnless {
                accessTokenOf(it.json, account).isNullOrBlank()
            } ?: run {
                failed(account, "token endpoint returned no access token; NOT signed in, nothing written")
                null
            }
        } ?: return false
        val target = writeSignedIn(path, signedIn, account) ?: return false
        output.line("splice: signed in; credentials written to $target")
        return true
    }

    private suspend fun writeSignedIn(
        path: Path,
        signedIn: AuthJsonResult.Credential,
        account: OAuthLoginAccount?,
    ): Path? =
        Cancellables.runCatchingCancellable {
            if (account == null || account.primary) {
                underRefreshLock(path) { writeCredentialFile(path, mergedOntoDisk(path, signedIn)) }
                path
            } else {
                persistLabeled(path, account, signedIn.json)
            }
        }.getOrElse { failure ->
            val refused = failure as? OAuthAccountRefused
            val reason = refused?.reason ?: "credential persistence error: ${SafeFailureText.render(failure)}"
            failed(account, reason, kind = refused?.kind ?: OAuthLoginRefusal.DISK)
            null
        }

    /** Runs [write] under the lock a refresh of [credential] holds, so a refresh granted during the sign-in persists
     *  first and the sign-in lands over it. The lock file sits beside the credential, so its folder comes first. */
    private suspend fun <T> underRefreshLock(credential: Path, write: CredentialRefresh<T>): T {
        Files.createDirectories(credential.toAbsolutePath().parent)
        return CredentialLock.withLock(credential, block = write)
    }

    internal suspend fun persistIfSignedIn(
        path: Path,
        authJson: String,
        account: OAuthLoginAccount? = null,
    ): Boolean {
        val parsed = Cancellables.runCatchingCancellable {
            loginJson.parseToJsonElement(authJson) as? JsonObject
        }.onFailure {
            output.line("splice: token endpoint body did not parse (${SafeFailureText.render(it)})")
        }.getOrNull()
        val result = parsed?.let { AuthJsonResult.Credential(it) }
            ?: AuthJsonResult.Refused("token endpoint returned no access token; NOT signed in, nothing written")
        return persistIfSignedIn(path, result, account)
    }

    /** V4-298: the primary file is often the vendor CLI's own (auth.file), so a sign-in merges onto it as a
     *  refresh does (SH-10). The fields the CLI stores beside ours survive, and each key the sign-in writes
     *  replaces the old identity's whole, codex's and grok's nested `tokens` object included. What the old
     *  identity's sign-in derived from its account and this one names no value for goes with it
     *  ([AuthJsonResult.Credential.drops]). A file that is no JSON object is said and replaced; an absent one is
     *  the first sign-in. */
    private fun mergedOntoDisk(path: Path, signedIn: AuthJsonResult.Credential): String {
        val onDisk = Cancellables.runCatchingCancellable {
            loginJson.parseToJsonElement(Files.readString(path))
        }.fold(
            onSuccess = { it as? JsonObject ?: replacedWhole(path, "it is not a JSON object") },
            onFailure = { failure ->
                if (failure is NoSuchFileException) null else replacedWhole(path, SafeFailureText.render(failure))
            },
        )
        val kept = onDisk?.let { JsonObject(it - signedIn.drops) }
        val merged = CredentialJson.mergedCredentialJson(kept, signedIn.json)
        return loginJson.encodeToString(JsonObject.serializer(), merged)
    }

    /** Says that nothing in the credential at [path] can be kept, and why; there is nothing to merge onto. */
    private fun replacedWhole(path: Path, why: String): JsonObject? {
        output.line("splice: $path could not be read ($why); the sign-in replaces it whole")
        return null
    }

    private suspend fun persistLabeled(path: Path, account: OAuthLoginAccount, parsed: JsonObject): Path? {
        val label = account.resolvedLabel(parsed)
        if (label.isNullOrBlank()) {
            failed(account, "token endpoint returned no stable account id; NOT signed in, nothing written")
            return null
        }
        val files = OAuthAccountFiles(loginJson)
        val renewed = files.renewedLabel(account, path, label, parsed)
        val target = when {
            !account.tokenDerivedLabel -> writeLabeled(files, path, account, label, parsed)
            renewed == null -> writeTokenDerived(files, path, account, label, parsed)
            else -> writeLabeled(files, path, account, renewed, parsed).also {
                output.line(
                    "splice: that account was already added as '$renewed', so its login was renewed; " +
                        "saved credentials as ${it.fileName}",
                )
            }
        }
        account.recordPersistedLabel(target.fileName.toString().removeSuffix(".json"))
        account.releaseReservation()
        return target
    }

    /** Writes the sign-in as the added login [label], a new one or one signed in again. */
    private suspend fun writeLabeled(
        files: OAuthAccountFiles,
        path: Path,
        account: OAuthLoginAccount,
        label: String,
        parsed: JsonObject,
    ): Path {
        val credential = files.poolDir(account.kind, path).resolve("$label$JSON_SUFFIX")
        val written = underRefreshLock(credential) { files.writeLabeledRenewal(account.kind, path, label, parsed) }
        account.recordSetAsideQuota(written.setAsideQuota)
        written.setAsideQuota?.let { archive ->
            output.line(
                "splice: renewed '$label'; old usage record set aside as ${archive.fileName}; " +
                    "usage is read again on the next request",
            )
        }
        return written.file
    }

    /** Files a new login under its token-derived label. No refresh can be in flight for it, so it takes no lock. */
    private fun writeTokenDerived(
        files: OAuthAccountFiles,
        path: Path,
        account: OAuthLoginAccount,
        label: String,
        parsed: JsonObject,
    ): Path {
        val written = files.writeTokenDerived(account.kind, path, label, parsed)
        written.retainedQuota?.let { quota ->
            output.line(
                "splice: retained quota in ${quota.fileName}; saved credentials as ${written.file.fileName}",
            )
        }
        return written.file
    }

    /** Reads the access token through the account's [splice.upstream.credentials.CredentialShape.material]
     *  (never `presented()`, since Muse stores its account token in `access_token` before minting a key). */
    private fun accessTokenOf(obj: JsonObject, account: OAuthLoginAccount?): String? {
        val shape = account?.kind?.let { StoredCredential().shapeFor(it.wire) }
        if (shape != null) return shape.material(obj)?.access
        return JsonScalars.str(obj, "access_token")
            ?: (obj["tokens"] as? JsonObject)?.let { JsonScalars.str(it, "access_token") }
    }

    internal fun formHeaders(request: HttpRequestBuilder, identityHeaders: Map<String, String>) {
        request.header("Content-Type", "application/x-www-form-urlencoded")
        request.header("Accept", "application/json")
        identityHeaders.forEach { (k, v) -> request.header(k, v) }
    }

    // Provider error bodies are frequently not JSON (HTML, plain prose), so 'no error code' is the normal reading.
    internal fun errorCode(body: String): String {
        if (!body.trimStart().startsWith("{")) return ""
        return try {
            (loginJson.parseToJsonElement(body) as? JsonObject)?.let { obj ->
                JsonScalars.str(obj, "error")
            }
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("oauth.login_io.parse_error_code", failure)
            null
        }.orEmpty()
    }

    internal fun sanitize(s: String): String = s.filter { !it.isISOControl() }.take(ERR_BODY_CAP)

    /** What a refused provider call says on the terminal: the HTTP status and the OAuth error code, never the body,
     *  which can carry a token or an email the person never asked to see in a log (OAuthLoginFlow states the same rule
     *  for its token exchange). Every device flow words its refusals through here. */
    internal fun refusal(what: String, status: Int, body: String): String {
        val code = errorCode(body)
        return "splice: $what (HTTP $status)" + if (code.isEmpty()) "" else ": ${sanitize(code)}"
    }
}

// V4-122: ONE error-body truncation width for the login flow, read by both files that render one
// (this one and OAuthLoginFlow). Two widths would make the SAME upstream error read differently
// depending on which path surfaced it, which is the whole reason the checker held the name as a
// scar. Internal rather than private so the sibling in this package reads this declaration instead
// of keeping its own copy.
internal const val ERR_BODY_CAP = 300
