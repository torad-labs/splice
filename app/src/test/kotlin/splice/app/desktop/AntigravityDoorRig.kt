// What the Antigravity door tests stand on: Desktop's door over a Gemini provider joined to a scripted agy, which
// speaks ACP from a shell script in the test's own folder. Shared by DesktopDoorAntigravityTest and
// DesktopDoorAntigravityToolTest.
package splice.app.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertTrue
import splice.app.provider.AntigravityJoin
import splice.app.provider.ServingProviders
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.desktop.DesktopCaller
import splice.desktop.DesktopDoor
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.lane.TerminalDoor
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.speed.SessionSpeeds
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path

internal class AntigravityDoorRig(private val tempDir: Path) {
    suspend fun harness(delayedInstall: Boolean = false, mode: GeminiTestMode? = null): AntigravityDoorHarness {
        val script = tempDir.resolve("test-agent")
        if (!delayedInstall) writeFakeAgy(script)
        val log = LogSink {}
        val statePaths = StatePaths(baseOverride = tempDir.resolve("state"))
        val desktopKey = DesktopKey(statePaths.desktopKeyFile, log)
        val records = DesktopRecords(statePaths.desktopFile, log).also { r ->
            r.update { it.copy(on = true) }
        }
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val provider = AntigravityJoin(
            ConfigService(statePaths),
            log,
            policies = mode?.policies,
            modes = mode?.direct(),
            waiter = Waiter { delay -> if (delay > 0 && delayedInstall) writeFakeAgy(script) },
            command = listOf(script.toString(), "acp"),
        )
        val serving = ServingProviders { emptyList() }
        assertTrue(provider.join(engineScope), "Gemini did not join after startup")
        val published = PublishedCatalog(CatalogFile(statePaths.modelCatalogFile, log), Dispatchers.IO)
        val providers = DesktopProviders(
            serving = serving,
            desktopOnly = provider,
            aliases = SelectorAliases(emptyList()),
            published = published,
        )
        val terminal = TerminalDoor(Topology(), statePaths, log)
        val (_, terminalCaller) = terminal.open(providers, "http://127.0.0.1:3096/door")
        val launchSpec = requireNotNull(terminal.launch())
        val termToken = requireNotNull(launchSpec.env["ANTHROPIC_AUTH_TOKEN"])
        val speeds = SessionSpeeds()
        val door = DesktopDoor(
            callers = listOf(DesktopCaller(desktopKey, records, log), terminalCaller),
            providers = providers,
            sessionSpeeds = speeds,
        )
        return AntigravityDoorHarness(door, providers, desktopKey, termToken, speeds, provider, engineScope)
    }

    private fun writeFakeAgy(script: Path) {
        Files.writeString(
            script,
            """
            #!/usr/bin/env bash
            set -euo pipefail
            [[ "$1" == acp ]]
            # Both the roster probe and a new chat must be excluded before the child reads its first request.
            [[ -f .seatd-no-mirror && ! -s .seatd-no-mirror ]]
            while IFS= read -r line; do
              if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
              elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
                url=${'$'}(echo "${'$'}line" | sed -n 's/.*"url":"\([^"]*\)".*/\1/p')
                auth=${'$'}(echo "${'$'}line" | sed -n 's/.*"value":"\(Bearer [^"]*\)".*/\1/p')
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-door\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gemini-4-neon\",\"options\":[{\"value\":\"gemini-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
                echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-door","update":{"sessionUpdate":"usage_update","used":0,"size":1048576}}}'
              elif [[ "${'$'}line" == *'"method":"session/cancel"'* ]]; then
                : > "$tempDir/signals/cancelled"
              elif [[ "${'$'}line" == *'"method":"session/close"'* ]]; then
                echo '{"jsonrpc":"2.0","id":3,"result":{}}'
              elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
              elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
                [[ "${'$'}line" =~ '"id":'([0-9]+) ]]
                id=${'$'}{BASH_REMATCH[1]}
                reply="Hello from Gemini 4 Neon"
                if [[ -f "$tempDir/large-prompts" ]]; then
                  printf '%s %s\n' "${'$'}${'$'}" "${'$'}line" >> "$tempDir/large-prompts"
                fi
                if [[ "${'$'}line" == *"Keep the tail"* || "${'$'}line" == *"detailed summary of this conversation"* ]]; then
                  reply="Gemini received the tail"
                fi
                if [[ "${'$'}line" == *check-mode* ]]; then
                  rpc() { curl -fsS "${'$'}url" -H "Authorization: ${'$'}auth" -H "Content-Type: application/json" -d "${'$'}1"; }
                  tools=${'$'}(rpc '{"jsonrpc":"2.0","id":4,"method":"tools/list"}')
                  reply=not-offered
                  if [[ "${'$'}tools" == *mcp__example__read* ]]; then
                    notice=${'$'}(echo "${'$'}tools" | sed -n 's/.*"description":"\(notice-[^"]*\)".*/\1/p')
                    if [[ "${'$'}line" == *after-handover* ]]; then
                      : > "$tempDir/signals/asked"
                      until [[ -f "$tempDir/signals/handed-over" ]]; do sleep 0.05; done
                    fi
                    action=inbox
                    if [[ "${'$'}line" == *slow-tool* ]]; then action=wait; fi
                    answer=${'$'}(rpc '{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"mcp__example__read","arguments":{"action":"'"${'$'}action"'"}}}')
                    reply="${'$'}notice:${'$'}(echo "${'$'}answer" | sed -n 's/.*"text":"\([^"]*\)".*/\1/p')"
                  fi
                fi
                echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-door\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"${'$'}reply\"}}}}"
                if [[ "${'$'}line" == *hold-open* ]]; then continue; fi
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":8,\"outputTokens\":6}}}"
              fi
            done
            """.trimIndent() + "\n",
        )
        assertTrue(script.toFile().setExecutable(true))
    }
}

internal class AntigravityDoorHarness(
    val door: DesktopDoor,
    val providers: DesktopProviders,
    val desktopKey: DesktopKey,
    val termToken: String,
    val speeds: SessionSpeeds,
    private val provider: AntigravityJoin,
    private val scope: CoroutineScope,
) : AutoCloseable {
    suspend fun refresh() {
        if (provider.refresh(scope)) providers.publish()
    }

    /** What a daemon that hands over does here: the chats that are answering are kept, and the background work
     *  ends. How many replies were kept. */
    fun handOver(): Int = provider.retire().also { scope.cancel() }

    override fun close() {
        provider.close()
        scope.cancel()
    }
}
