// The install canary boots a candidate jar against a sanitized topology: not a secret, listener, prompt or outbound
// side effect may cross into the scratch config, while the provider dialects, models, windows, discovery filters and
// head rules that boot checks read do.
package splice.core.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.model.ExtraWindow
import splice.core.model.ModelEntry
import splice.core.model.WindowRule
import splice.core.prompt.SystemPromptMode

class CanaryTopologyTest {
    private val secrets = listOf(
        "SECRET_HEADER", "SECRET_COMMAND", "SECRET_LOGIN", "SECRET_FILE", "SECRET_ENV", "SECRET_CA",
        "SECRET_WRAPPER", "SECRET_HEAD_PROMPT", "SECRET_STATE",
    )

    private val provider = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "https://user:pw@provider.invalid/v1?token=SECRET_URL_TOKEN#frag",
        auth = AuthConfig(
            kind = "command",
            credentialCommand = "sh -c 'echo SECRET_COMMAND'",
            loginCommand = "login --with SECRET_LOGIN",
            file = "/home/user/SECRET_FILE",
            env = "SECRET_ENV",
        ),
        extraHeaders = mapOf("Authorization" to "Bearer SECRET_HEADER", "x-trace" to "SECRET_HEADER"),
        caFile = "/etc/SECRET_CA.pem",
        forwardHeaders = listOf("x-trace"),
        sendVersion = true,
        models = listOf(ModelEntry(id = "demo-1", label = "Demo", contextWindow = 200_000)),
        extraWindows = listOf(ExtraWindow(id = "demo-aux", contextWindow = 150_000)),
        windowRules = listOf(WindowRule(prefix = "demo-", contextWindow = 140_000)),
        defaultContextWindow = 128_000,
        local = true,
        modelsUrl = "https://user:pw@provider.invalid/models?key=SECRET_URL_TOKEN",
        discovery = ModelDiscoveryConfig(include = listOf("demo-*"), exclude = listOf("demo-old*"), family = "vast"),
        upstreams = listOf(
            UpstreamConfig(name = "one", url = "http://user:pw@127.0.0.1:8000/v1?key=SECRET_URL_TOKEN"),
        ),
        healthSeconds = 9,
        picker = true,
        systemPrompt = "SECRET_PROMPT",
        systemPromptFile = "/home/user/SECRET_FILE",
        systemPromptMode = SystemPromptMode.APPEND,
        systemPromptStrip = "SECRET_STRIP",
        systemPromptStripFile = "/home/user/SECRET_STRIP",
        overrides = mapOf(
            "historyRetentionDays" to "7",
            "telemetryOtlpHeaders" to "{\"Authorization\":\"Bearer SECRET_TELEMETRY\"}",
        ),
    )

    private val head = HeadConfig(
        provider = "demo",
        port = 3101,
        discoveryPrefix = "claude-demo--",
        pinnedModel = "demo-1",
        modelSlots = mapOf("opus" to "demo-1"),
        contextWindow = 180_000,
        overrides = mapOf(
            "historyRetentionDays" to "3",
            "telemetryOtlpEndpoint" to "https://user:pass@collector.invalid?token=SECRET_TELEMETRY",
        ),
        claude = ClaudeWrapperConfig(command = "claude-SECRET_WRAPPER", configDir = "/home/user/SECRET_FILE"),
        systemPrompt = "SECRET_HEAD_PROMPT",
        systemPromptFile = "/home/user/SECRET_HEAD_PROMPT",
        systemPromptMode = SystemPromptMode.REPLACE,
        systemPromptStrip = "SECRET_STRIP",
        systemPromptStripFile = "/home/user/SECRET_STRIP",
    )

    private val topology = Topology(
        daemon = DaemonConfig(
            controlPort = 3096,
            stateDir = "/home/user/SECRET_STATE",
            autoUpdate = true,
            alertCommand = listOf("sh", "-c", "echo SECRET_COMMAND"),
            refreshPrices = true,
            antigravity = true,
            systemPromptStrip = "SECRET_STRIP",
            systemPromptStripFile = "/home/user/SECRET_STRIP",
        ),
        defaults = mapOf(
            "historyRetentionDays" to "35",
            "port" to "5555",
            "controlPort" to "5556",
            "chatgptApiBase" to "https://user:pw@api.invalid/v1?key=SECRET_URL_TOKEN",
            "telemetryOtlpEndpoint" to "https://user:pw@collector.invalid?token=SECRET_TELEMETRY",
            "telemetryOtlpHeaders" to "{\"Authorization\":\"Bearer SECRET_TELEMETRY\"}",
        ),
        providers = mapOf(
            "demo" to provider,
            "empty" to provider.copy(auth = AuthConfig(kind = "api-key", env = "SECRET_ENV")),
        ),
        heads = mapOf("demo" to head),
        share = ShareConfig(enabled = true, port = 7777),
        remote = mapOf("dev" to RemoteConfig("http://user:pw@host.invalid?token=SECRET_URL_TOKEN")),
        server = ServerConfig(listen = "0.0.0.0:3443", commands = listOf("demo"), tlsKey = "/home/user/SECRET_FILE"),
    )

    private val sanitized = CanaryTopology(topology).sanitized(controlPort = 41000, headPorts = mapOf("demo" to 41001))

    @Test
    fun `no secret, credential, header, prompt, telemetry or listener survives`() {
        val text = sanitized.providers.values.fold(sanitized.daemon.toString()) { acc, item -> acc + item + item.auth }
        for (secret in secrets) {
            assertFalse(text.contains(secret), "$secret survived in the topology")
        }
        assertTrue(sanitized.defaults.filterKeys { it.startsWith("telemetry") }.isEmpty())
        assertFalse(sanitized.defaults.containsKey("port") || sanitized.defaults.containsKey("controlPort"))
        assertTrue(sanitized.providers.getValue("demo").extraHeaders.isEmpty())
        assertNull(sanitized.providers.getValue("demo").caFile)
        assertNull(sanitized.providers.getValue("demo").systemPrompt)
        assertNull(sanitized.providers.getValue("demo").systemPromptFile)
        assertNull(sanitized.providers.getValue("demo").systemPromptMode)
        assertNull(sanitized.providers.getValue("demo").systemPromptStrip)
        assertNull(sanitized.providers.getValue("demo").systemPromptStripFile)
        assertNull(sanitized.heads.getValue("demo").systemPrompt)
        assertNull(sanitized.heads.getValue("demo").systemPromptFile)
        assertNull(sanitized.heads.getValue("demo").systemPromptMode)
        assertNull(sanitized.heads.getValue("demo").systemPromptStrip)
        assertNull(sanitized.heads.getValue("demo").systemPromptStripFile)
        assertNull(sanitized.daemon.systemPromptStrip)
        assertNull(sanitized.daemon.systemPromptStripFile)
        assertEquals(ClaudeWrapperConfig(), sanitized.heads.getValue("demo").claude)
        // A head with no scratch port of its own would listen on the live one.
        assertThrows(NoSuchElementException::class.java) { CanaryTopology(topology).sanitized(41000, emptyMap()) }
        assertEquals(ShareConfig(), sanitized.share)
        assertEquals(ServerConfig(), sanitized.server)
        assertTrue(sanitized.remote.isEmpty())
        assertEquals(
            DaemonConfig(controlPort = 41000, refreshPrices = false, antigravity = false),
            sanitized.daemon,
        )
    }

    @Test
    fun `auth keeps only its kind, with a placeholder command that never runs the operator command`() {
        val command = sanitized.providers.getValue("demo").auth
        assertEquals(AuthConfig(kind = "command", credentialCommand = "true"), command)
        val apiKey = sanitized.providers.getValue("empty").auth
        assertEquals(AuthConfig(kind = "api-key"), apiKey)
    }

    @Test
    fun `URLs lose userinfo, query and fragment`() {
        val demo = sanitized.providers.getValue("demo")
        assertEquals("https://provider.invalid/v1", demo.baseUrl)
        assertEquals("https://provider.invalid/models", demo.modelsUrl)
        assertEquals("http://127.0.0.1:8000/v1", demo.upstreams.single().url)
        assertEquals("https://api.invalid/v1", sanitized.defaults.getValue("chatgptApiBase"))
    }

    @Test
    fun `provider models, windows, discovery, quirks and head rules stay for the boot checks`() {
        val demo = sanitized.providers.getValue("demo")
        assertEquals(provider.dialect, demo.dialect)
        assertEquals(provider.models, demo.models)
        assertEquals(provider.extraWindows, demo.extraWindows)
        assertEquals(provider.windowRules, demo.windowRules)
        assertEquals(provider.defaultContextWindow, demo.defaultContextWindow)
        assertEquals(provider.local, demo.local)
        assertEquals(provider.forwardHeaders, demo.forwardHeaders)
        assertEquals(provider.sendVersion, demo.sendVersion)
        assertEquals(provider.discovery, demo.discovery)
        assertEquals(provider.healthSeconds, demo.healthSeconds)
        assertEquals(provider.picker, demo.picker)
        assertEquals(mapOf("historyRetentionDays" to "7"), demo.overrides)
        assertEquals("35", sanitized.defaults.getValue("historyRetentionDays"))
        val keptHead = sanitized.heads.getValue("demo")
        assertEquals(41001, keptHead.port)
        assertEquals(head.provider, keptHead.provider)
        assertEquals(head.discoveryPrefix, keptHead.discoveryPrefix)
        assertEquals(head.pinnedModel, keptHead.pinnedModel)
        assertEquals(head.modelSlots, keptHead.modelSlots)
        assertEquals(head.contextWindow, keptHead.contextWindow)
        assertEquals(mapOf("historyRetentionDays" to "3"), keptHead.overrides)
    }
}
