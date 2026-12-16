// NEW: server mode (docs/specs/server-mode.md, F15). `GET /server/install`: serves a POSIX shell bootstrap script
// pointing at `[server.client] download_url` and this server's origin so a new laptop installs the team's client
// build and joins the server in one command.
package splice.server.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respondText
import splice.core.server.SERVER_ROOT
import splice.core.topology.ServerConfig
import splice.core.wire.HTTPS_SCHEME
import splice.core.wire.HTTP_SCHEME
import splice.core.wire.HttpStatus
import splice.server.caller.ClientAddresses
import splice.share.RefusalVoice

internal class ClientInstallRoute(
    private val server: ServerConfig,
    private val addresses: ClientAddresses,
    private val secure: Boolean,
    private val voice: RefusalVoice,
) {
    private val route = listOf(SERVER_ROOT, INSTALL_SEGMENT)

    fun asks(call: ApplicationCall, path: List<String>): Boolean =
        path == route && call.request.httpMethod == HttpMethod.Get

    suspend fun answer(call: ApplicationCall) {
        val base = server.client.downloadUrl?.trim()?.trimEnd('/')
            ?: return voice.refuse(call, HttpStatus.NOT_FOUND, "client distribution is not configured on this server")
        if (!base.startsWith("https://", ignoreCase = true)) {
            return voice.refuse(call, HttpStatus.CONFLICT, "set an HTTPS client download_url before installing")
        }
        val origin = reachedAt(call)
        val header = """
            #!/bin/sh
            set -eu
            export SPLICE_RELEASE_BASE_URL=${shellQuote(base)}
            minimum=${shellQuote(server.client.minimum.orEmpty())}
            server=${shellQuote(origin)}
        """.trimIndent()
        val script = $$"""
            # Never join through a stale PATH entry or run a partial download.
            installer=$(curl -fsSL --proto '=https' --proto-redir '=https' "$SPLICE_RELEASE_BASE_URL/install.sh")
            test -n "$installer" || { echo "splice: empty installer from team mirror" >&2; exit 1; }
            printf '%s\n' "$installer" | bash
            cli="${SPLICE_BIN_DIR:-$HOME/.local/bin}/splice"
            installed=$("$cli" version)
            if [ -n "$minimum" ]; then
              perl -Mversion -e '
                my ($installed, $minimum) = @ARGV;
                $installed =~ s/^splice // or die "splice: unexpected version response\n";
                die "splice: mirror supplied $installed, team requires $minimum or newer\n"
                  if version->parse("v$installed") < version->parse("v$minimum");
              ' "$installed" "$minimum"
            fi
            if [ "${SPLICE_NONINTERACTIVE:-0}" = 1 ] || { [ ! -t 1 ] && [ "${SPLICE_NONINTERACTIVE:-}" != 0 ]; }; then
              echo "Team sign-in pending. Run:"
              printf '"%s" login %s\n"%s" remote add %s\n' "$cli" "$server" "$cli" "$server"
              exit 0
            fi
            "$cli" login "$server"
            "$cli" remote add "$server"
        """.trimIndent() + "\n"
        call.respondText("$header\n$script", ContentType.parse(SHELL_CONTENT_TYPE))
    }

    private fun reachedAt(call: ApplicationCall): String {
        val peer = call.request.origin.remoteAddress
        val headers = call.request.headers
        val scheme = addresses.proxied(peer, headers[HttpHeaders.XForwardedProto])?.lowercase()
            ?.takeIf { it == HTTP_SCHEME || it == HTTPS_SCHEME }
            ?: if (secure) HTTPS_SCHEME else HTTP_SCHEME
        val host = (addresses.proxied(peer, headers[HttpHeaders.XForwardedHost]) ?: headers[HttpHeaders.Host])
            ?.takeIf(INSTALL_AUTHORITY::matches)
            ?: "${call.request.origin.localAddress}:${call.request.origin.localPort}"
        return "$scheme://$host"
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"
}

private const val INSTALL_SEGMENT = "install"
private const val SHELL_CONTENT_TYPE = "text/x-shellscript; charset=utf-8"
private val INSTALL_AUTHORITY = Regex("""^(\[[0-9A-Fa-f:.]+]|[A-Za-z0-9.-]+)(:\d{1,5})?$""")
