// NEW: V4-34 — splice add-model writes through SelectPrompt and MultiSelectPrompt.
// Cancel and a non-TTY empty selection leave the seeded file byte-identical.
//
// Nov 30, 2026 (0.7.0): heads are not supported, so add-model edits the OpenRouter provider's own model rows. These
// tests seed a providers-only file from the shipped OpenRouter profile (AddProfiles.toml) with one row cut out, and
// read what a person sees after the add: the row on the provider, its window and its price. The tests of a head's
// `models = [...]` roster (its comments, brackets, header spellings and quoted head key) went with the roster editor.
package splice.configuration.add

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.terminal.KeyReader
import splice.terminal.MultiSelectPrompt
import splice.terminal.SelectPrompt
import splice.terminal.SttyCommand
import splice.terminal.SttyResult
import splice.terminal.TerminalMode
import splice.topology.TopologyLoader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class AddModelsTest {

    @Test
    fun `choosing a remaining model adds its row to the provider on a providers-only file`(@TempDir dir: Path) {
        val path = seed(dir)
        val seeded = TopologyLoader.loadOrMaterialize(path)
        assertTrue(seeded.heads.isEmpty(), "the seed declares no head")
        assertFalse(LUNA in seeded.providers.getValue("openrouter").models.map { it.id })
        assertTrue(addFirstRemaining(path), "add-model wrote nothing")
        val after = TopologyLoader.loadOrMaterialize(path)
        assertTrue(after.heads.isEmpty(), "add-model wrote a head")
        val row = requireNotNull(after.providers.getValue("openrouter").models.firstOrNull { it.id == LUNA }) {
            "the added row never parsed back"
        }
        val curated = profile().models.first { it.id == LUNA }
        assertEquals("GPT-6 Luna", row.label)
        assertEquals(1_050_000L, row.contextWindow)
        assertEquals(requireNotNull(curated.rates) { "the profile ships $LUNA with no card" }, row.rates)
    }

    @Test
    fun `everything the file held survives the add byte-for-byte`(@TempDir dir: Path) {
        val path = seed(dir)
        val before = Files.readString(path)
        assertTrue(addFirstRemaining(path))
        assertTrue(Files.readString(path).startsWith(before.trimEnd('\n')), "the file was rewritten, not appended to")
    }

    @Test
    fun `a provider that declares every row offers nothing and writes nothing`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        Files.writeString(path, AddProfiles().toml(profile(), "openrouter"))
        val before = Files.readString(path)
        assertTrue(AddModelOffers().of(TopologyLoader.parse(before)).single().remaining.isEmpty())
        assertFalse(addFirstRemaining(path))
        assertEquals(before, Files.readString(path))
    }

    @Test
    fun `a file with no OpenRouter provider writes nothing`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        val deepseek = requireNotNull(AddProfiles().find("deepseek"))
        Files.writeString(path, AddProfiles().toml(deepseek, "deepseek"))
        val before = Files.readString(path)
        assertFalse(addFirstRemaining(path))
        assertEquals(before, Files.readString(path))
    }

    @Test
    fun `with two OpenRouter providers the person picks one, and the row lands on it alone`(@TempDir dir: Path) {
        val path = seed(dir)
        val second = AddProfiles().toml(profile(), "or2", "openrouter")
        Files.writeString(path, Files.readString(path) + withoutProviderRow(second, LUNA, "or2"))
        // Down once to the second provider, then pick the first remaining model.
        val wrote = verb(
            select = Keyboard(byteArrayOf(ESC, '['.code.toByte(), 'B'.code.toByte(), ENTER), tty = true),
            multi = Keyboard(byteArrayOf(SPACE, ENTER), tty = true),
        ).add(path)
        assertEquals(AddModelsResult.Written, wrote)
        val providers = TopologyLoader.loadOrMaterialize(path).providers
        assertTrue(LUNA in providers.getValue("or2").models.map { it.id }, "the picked provider lacks the row")
        assertFalse(LUNA in providers.getValue("openrouter").models.map { it.id }, "the other provider got the row")
    }

    @Test
    fun `cancel at the provider picker leaves the file byte-identical`(@TempDir dir: Path) {
        val path = seed(dir)
        Files.writeString(path, Files.readString(path) + AddProfiles().toml(profile(), "or2", "openrouter"))
        val before = Files.readString(path)
        val wrote = verb(select = Keyboard(byteArrayOf(ESC), tty = true)).add(path)
        assertEquals(AddModelsResult.NothingWritten, wrote)
        assertEquals(before, Files.readString(path))
    }

    @Test
    fun `non-TTY empty selection writes nothing`(@TempDir dir: Path) {
        val path = seed(dir)
        val before = Files.readString(path)
        assertEquals(AddModelsResult.NothingWritten, verb().add(path))
        assertEquals(before, Files.readString(path))
    }

    @Test
    fun `a commented-out row does not hide the model from the offer`(@TempDir dir: Path) {
        val path = seed(dir)
        Files.writeString(path, Files.readString(path) + "# id = \"$LUNA\"\n")
        assertTrue(addFirstRemaining(path), "add-model wrote nothing")
        val provider = TopologyLoader.loadOrMaterialize(path).providers.getValue("openrouter")
        assertTrue(LUNA in provider.models.map { it.id }, "the commented-out row hid the add")
        assertTrue("# id = \"$LUNA\"" in Files.readString(path), "the operator's comment was rewritten")
    }

    // ---- fail closed: nothing is written that cannot be re-parsed ------------------------------

    @Test
    fun `a composition the loader rejects is refused with its reason`(@TempDir dir: Path) {
        val text = Files.readString(seed(dir))
        val luna = profile().models.first { it.id == LUNA }
        // A provider table the file lacks: its rows alone are a provider with no address, which the loader refuses.
        val plan = AddModelPlan(AddModelOffer("ghost", listOf(luna)), listOf(luna))
        val composed = AddModelCompose()(text, plan)
        val sentence = (composed as AddModelComposed.Refused).sentence
        assertTrue(sentence.startsWith("the models do not parse with splice.toml"), sentence)
    }

    // ---- the file is read again before the rename -----------------------------------

    /** The verb used to read splice.toml before its prompts and renamed its composition over
     *  whatever the file held after them, so an edit made while the picker was open was lost. */
    @Test
    fun `an edit made while the picker is open is kept and the add refuses`(@TempDir dir: Path) {
        val path = seed(dir)
        val edit = "\n# edited while add-model was open\n"
        val keys = object : InputStream() {
            private val picks = ByteArrayInputStream(byteArrayOf(SPACE, ENTER))
            private var edited = false

            override fun read(): Int {
                if (!edited) Files.writeString(path, edit, StandardOpenOption.APPEND).also { edited = true }
                return picks.read()
            }
        }

        val refused = verb(multi = Keyboard(keys, tty = true)).add(path) as AddModelsResult.Refused

        assertTrue(refused.sentence.contains("changed while add-model was open"), refused.sentence)
        val after = Files.readString(path)
        assertTrue(after.endsWith(edit), "the edit made during the prompt was overwritten")
        assertFalse(LUNA in TopologyLoader.parse(after).providers.getValue("openrouter").models.map { it.id })
    }

    private fun profile(): AddProfile = requireNotNull(AddProfiles().find("openrouter"))

    /** The shipped OpenRouter profile as `splice add openrouter` writes it, less the [LUNA] row, so one is left to add. */
    private fun seed(dir: Path): Path {
        val path = dir.resolve("splice.toml")
        Files.writeString(path, withoutProviderRow(AddProfiles().toml(profile(), "openrouter"), LUNA, "openrouter"))
        return path
    }

    /** [text] with the `[[providers.<key>.models]]` block for [id] cut out. */
    private fun withoutProviderRow(text: String, id: String, key: String): String {
        val lines = text.lines()
        val row = lines.indexOfFirst { it == "id = \"$id\"" }
        require(row > 0 && lines[row - 1] == "[[providers.$key.models]]") { "the profile provider block shape changed" }
        return (lines.subList(0, row - 1) + lines.subList(row + PROVIDER_ROW_LINES, lines.size)).joinToString("\n")
    }

    /** The first model the provider does not declare yet, picked; true when it was written. */
    private fun addFirstRemaining(path: Path): Boolean =
        verb(multi = Keyboard(byteArrayOf(SPACE, ENTER), tty = true)).add(path) == AddModelsResult.Written

    /** What one prompt reads from: the bytes the operator types, and whether a terminal is attached. */
    private class Keyboard(private val input: InputStream, val tty: Boolean = false) {
        constructor(keys: ByteArray, tty: Boolean = false) : this(ByteArrayInputStream(keys), tty)

        fun reader() = KeyReader(input)
    }

    private fun verb(
        select: Keyboard = Keyboard(byteArrayOf()),
        multi: Keyboard = Keyboard(byteArrayOf()),
    ): AddModelVerb = AddModelVerb(
        select = SelectPrompt(
            keys = select.reader(),
            terminal = idle(select.tty),
            out = StringBuilder(),
            hasConsole = { select.tty },
        ),
        multi = MultiSelectPrompt(
            keys = multi.reader(),
            terminal = idle(multi.tty),
            out = StringBuilder(),
            hasConsole = { multi.tty },
        ),
    )

    private fun idle(tty: Boolean): TerminalMode = TerminalMode(
        stty = SttyCommand { args ->
            if (args.getOrNull(1) == "-g") SttyResult(0, "SAVED") else SttyResult(0, "")
        },
        hasConsole = { tty },
        addHook = {},
        removeHook = {},
    )
}

private const val ESC: Byte = 27
private const val SPACE: Byte = 32
private const val ENTER: Byte = 13

private const val LUNA = "openai/gpt-6-luna"

// why: the `id =` line, label, context_window and the rates card, since every openrouter row is priced (V4-434)
private const val PROVIDER_ROW_LINES = 4
