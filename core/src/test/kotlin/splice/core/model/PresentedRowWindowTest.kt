// NEW: V4-232's window arithmetic for a row the client resolves as a Claude model it knows (client_model).
// It can use the named model's built-in window instead of the launch env. The ordinary model used
// in this fixture has a 200k table window.
package splice.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PresentedRowWindowTest {
    private val boreal =
        ModelEntry("boreal-2-27b", "Boreal", contextWindow = 245_760L, clientModel = "claude-sonnet-4-6")

    private fun catalog(vararg rows: ModelEntry, pinned: String = rows.first().id) = ModelCatalog(
        discoveryPrefix = "claude-boreal--",
        models = rows.toList(),
        defaultContextWindow = 128_000L,
        pinnedModel = pinned,
    )

    @Test
    fun `a legacy client_model row never fabricates a hardcoded 200k window and respects real evidence`() {
        val cat = catalog(boreal)

        assertEquals(245_760L, cat.clientContextWindowFor("boreal-2-27b"))
        val raw = WindowUsage(cat).of("boreal-2-27b", ClientWindow.Hint())
        assertEquals(245_760L, raw.scale(245_760), "no hardcoded 200k discount")
        val upscaled = WindowUsage(cat).of("boreal-2-27b", ClientWindow.Hint(500_000))
        assertEquals(500_000L, upscaled.scale(245_760), "live larger session window still scales up to protect ceiling")
        assertFalse(cat.envGoverned("boreal-2-27b"))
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
    fun `an unpresented row beside it keeps the env the launch planted`() {
        val qwen = ModelEntry("qwen-local", "Qwen", contextWindow = 131_072L)
        val cat = catalog(boreal, qwen, pinned = "qwen-local")

        assertTrue(cat.envGoverned("qwen-local"))
        assertEquals(cat.clientLaunchWindow, cat.clientContextWindowFor("qwen-local"))
    }

    @Test
    fun `two rows over one upstream id keep their own answers, and an undeclared tier takes its upstream row's`() {
        val plain = ModelEntry("boreal-2-27b[500k]", "Boreal 500k", contextWindow = 500_000L)
        val cat = catalog(boreal, plain)

        assertTrue(cat.presented.covers("boreal-2-27b"))
        assertTrue(cat.presented.covers("claude-boreal--boreal-2-27b"), "the discovery-wrapped spelling")
        assertFalse(cat.presented.covers("boreal-2-27b[500k]"), "its own raw row presents nothing")
        assertTrue(cat.presented.covers("boreal-2-27b[1m]"), "undeclared: the upstream id's own row answers")
    }

    @Test
    fun `the overrides map each presented Claude model to its row, and a head presenting none has none`() {
        assertEquals(mapOf("claude-sonnet-4-6" to "boreal-2-27b"), catalog(boreal).presented.overrides)

        val plain = catalog(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000L))
        assertEquals(emptyMap<String, String>(), plain.presented.overrides)
        assertFalse(plain.presented.covers("gpt-5.6-sol"))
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
