// NEW: V4-232. A row's `client_model` once had the client resolve it as a Claude model it knows, with that model's
// window. The client holds the row's own name since head-catalog (Nov 19, 2026), so such a row's window is any row's.
package splice.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PresentedRowWindowTest {
    private val boreal =
        ModelEntry("boreal-2-27b", "Boreal", contextWindow = 245_760L, clientModel = "claude-sonnet-4-6")

    private fun catalog(vararg rows: ModelEntry) = ModelCatalog(
        discoveryPrefix = "claude-boreal--",
        models = rows.toList(),
        defaultContextWindow = 128_000L,
        pinnedModel = rows.first().id,
    )

    @Test
    fun `a legacy client_model row never fabricates a hardcoded 200k window and respects real evidence`() {
        val cat = catalog(boreal)

        assertEquals(245_760L, cat.clientContextWindowFor("boreal-2-27b"))
        val raw = WindowUsage(cat).of("boreal-2-27b", ClientWindow.Hint())
        assertEquals(245_760L, raw.scale(245_760), "no hardcoded 200k discount")
        val upscaled = WindowUsage(cat).of("boreal-2-27b", ClientWindow.Hint(500_000))
        assertEquals(500_000L, upscaled.scale(245_760), "live larger session window still scales up to protect ceiling")
        assertTrue(cat.envGoverned("boreal-2-27b"), "the launch's window is the client's, as for any row")
        assertEquals(
            300_000L,
            cat.clientContextWindowFor("boreal-2-27b", sessionWindow = 300_000L),
            "a live session window posted by the client is honored directly",
        )
    }

    @Test
    fun `a 294912 local model with legacy client_model never scales 293842 tokens down to 199274`() {
        val accel = ModelEntry(
            "Local-2-Small-W4A8-Accel",
            "Accel-Local",
            contextWindow = 294_912L,
            clientModel = "claude-sonnet-4-6",
        )
        val cat = ModelCatalog(
            discoveryPrefix = "claude-local-accel--",
            models = listOf(accel),
            defaultContextWindow = 294_912L,
            pinnedModel = accel.id,
        )
        val wrapped = cat.wrap(accel.id)
        val raw = WindowUsage(cat).of(wrapped, ClientWindow.Hint())
        assertEquals(293_842L, raw.scale(293_842L), "exact 1:1 tokens when client window is not overridden")
        val larger = WindowUsage(cat).of(wrapped, ClientWindow.Hint(500_000L))
        assertTrue(larger.scale(293_842L) > 490_000L, "larger live client window scales up so auto-compact triggers")
    }

    @Test
    fun `the overrides map each presented Claude model to its row, and a head presenting none has none`() {
        assertEquals(mapOf("claude-sonnet-4-6" to "boreal-2-27b"), catalog(boreal).presented.overrides)

        val plain = catalog(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000L))
        assertEquals(emptyMap<String, String>(), plain.presented.overrides)
    }

    @Test
    fun `a client_model the client cannot know, or one named twice, is refused at load`() {
        val unknown = assertThrows<IllegalArgumentException> { catalog(boreal.copy(clientModel = "boreal-large")) }
        assertTrue("claude-" in unknown.message.orEmpty(), unknown.message)

        val qwen = ModelEntry("qwen-local", "Qwen", contextWindow = 131_072L, clientModel = "claude-sonnet-4-6")
        val twice = assertThrows<IllegalArgumentException> { catalog(boreal, qwen) }
        assertTrue("claude-sonnet-4-6" in twice.message.orEmpty(), twice.message)
    }
}
