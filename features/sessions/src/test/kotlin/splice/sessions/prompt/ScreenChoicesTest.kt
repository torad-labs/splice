// WALLS for reading a session's choices off its screen. Every arm here is a screen a person could be
// looking at, written as the client draws it, because the whole point of reading the screen instead of
// keeping a list is that the client's drawing is the only authority on what the choices are.
package splice.sessions.prompt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.session.SessionKey

/** A permission prompt as Claude Code draws one, pointer and all. */
private val PERMISSION = """
    ⏺ Bash(rm -rf build/)
      ⎿  Running…

    Do you want to proceed?
    ❯ 1. Yes
      2. Yes, and don't ask again for Bash commands in this project
      3. No, and tell Claude what to do differently (esc)
""".trimIndent()

/** Claude Code 2.1.296's folder trust question as captured off a pane on Oct 12, 2026: its options carry no numbers,
 *  and pressing a digit on it does nothing. */
internal val trustScreen = """
────────────────────────────────────────────────────────────
 Accessing workspace:

 /tmp/trustprobe

 Quick safety check: Is this a project you created or one you trust? (Like your own code, a well-known open source
 project, or work from your team). If not, take a moment to review what's in this folder first.

 Claude Code'll be able to read, edit, and execute files here.

 Security guide

 ❯ No, exit
   Yes, I trust this folder

 Enter to confirm · Esc to cancel
""".trimIndent()

/** Claude's own question (AskUserQuestion) as Claude Code drew it up to 2.1.338, its words neutral: a description under
 *  each option, and a rule between the last two. */
internal val questionScreen = """
⏺ I need one thing from you first.

────────────────────────────────────────────────────────────
 ☐ Header color

│ Which color should the header use?

❯ 1. Amber
     Warm, and close to the logo.
  2. Blue
     Cool, and easier to read
     on a dark page.
  3. Type something.
────────────────────────────────────────────────────────────
  4. Chat about this

Enter to select · ↑/↓ to navigate · Esc to cancel
""".trimIndent()

/** The same question as Claude Code draws it from 2.1.339 on. */
internal val compactQuestionScreen = """
────────────────────────────────────────────────────────────
  Ask · Header color

  │ Which color should the header use?
  ❯ 1. Amber
       Warm, and close to the logo.
    2. Blue
       Cool, and easier to read.
    3. Type something else

  ↑/↓ to navigate · enter to select · esc to cancel
""".trimIndent()

class ScreenChoicesTest {
    private val choices = ScreenChoices()

    @Test
    fun `a question whose options carry descriptions is read whole, as either form of the client draws it`() {
        val before = choices.on(questionScreen)
        assertEquals(listOf("Amber", "Blue", "Type something.", "Chat about this"), before.choices.map { it.label })
        assertEquals(
            listOf(SessionKey.CHOICE_1, SessionKey.CHOICE_2, SessionKey.CHOICE_3, SessionKey.CHOICE_4),
            before.choices.map { it.key },
        )
        assertEquals("│ Which color should the header use?", before.asked, "the question sits above the first option")

        val now = choices.on(compactQuestionScreen)
        assertEquals(listOf("Amber", "Blue", "Type something else"), now.choices.map { it.label })
        assertEquals(listOf(true, false, false), now.choices.map { it.here })
        assertTrue(now.panel.any { it.text == "Ask · Header color" }, "its panel starts at the rule above it")
    }

    @Test
    fun `an option cut to fit a card is held to the words the card had`() {
        val label = "Keep the current header color until the new brand guide has been approved by everyone"
        val offer = choices.on("Which one?\n❯ 1. $label\n  2. Blue\n")

        assertFalse(offer.moved(SessionKey.CHOICE_1, label.take(80), shown = null))
        assertTrue(offer.moved(SessionKey.CHOICE_1, "Keep", shown = null), "a shorter label is another option")
        assertTrue(offer.moved(SessionKey.CHOICE_2, label.take(80), shown = null))
    }

    @Test
    fun `a menu drawn without numbers is still read, in order, pointer and all, and marked as answered by pointing`() {
        val offer = choices.on(trustScreen)

        assertTrue(offer.offering, "the trust question is a question")
        assertTrue(offer.pointed, "its digits answer nothing, so it is answered by moving the pointer")
        assertEquals(listOf("No, exit", "Yes, I trust this folder"), offer.choices.map { it.label })
        assertEquals(listOf(true, false), offer.choices.map { it.here })
        assertTrue(offer.panel.any { it.text.startsWith("Quick safety check") }, "the question comes with its panel")
        assertTrue(offer.panel.any { it.text == "/tmp/trustprobe" }, "and the folder it asks about")
    }

    @Test
    fun `the input box's own mark at the margin is never read as a menu`() {
        val offer = choices.on("────────────\n❯ fix the totals\n────────────\n")

        assertFalse(offer.offering)
        assertEquals("fix the totals", offer.draft)
    }

    @Test
    fun `a menu quoted in the last reply above the input box is not a menu, and the box is still read`() {
        val reply = "⏺ It asks this:\n   ❯ 1. Yes\n     2. No\n"
        val offer = choices.on(reply + "────────────\n❯ fix the totals\n────────────\n")

        assertFalse(offer.offering)
        assertEquals("fix the totals", offer.draft)
    }

    @Test
    fun `the choices are the ones the client drew, in order, each with the key that answers it`() {
        val offer = choices.on(PERMISSION)

        assertTrue(offer.offering, "a screen showing a permission is offering something")
        assertEquals(
            listOf(SessionKey.CHOICE_1, SessionKey.CHOICE_2, SessionKey.CHOICE_3),
            offer.choices.map { it.key },
        )
        assertEquals(
            listOf(
                "Yes",
                "Yes, and don't ask again for Bash commands in this project",
                "No, and tell Claude what to do differently (esc)",
            ),
            offer.choices.map { it.label },
            "the words are the client's own, kept whole, with the number and the pointer taken off",
        )
    }

    @Test
    fun `the option the client is pointing at is the one marked here`() {
        val offer = choices.on(PERMISSION)

        assertEquals(
            listOf(true, false, false),
            offer.choices.map { it.here },
            "ACCEPT answers the option the person is on, so the card has to know which one that is",
        )
    }

    /** Claude Code 2.1.296's Bash permission, as captured off a real pane on Oct 10, 2026. */
    @Test
    fun `the whole prompt above the choices comes back, with what it runs framed, so nothing is approved blind`() {
        val screen = """
              Running the tax tests
              ⎿  $ npm test -- tax.spec.ts

            ────────────────────────────────────────
             Bash command
             Run the tax tests
            ╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
             npm test -- tax.spec.ts
            ╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
             This command requires approval

             Do you want to proceed?
             ❯ 1. Yes
               2. Yes, and don’t ask again for: npm test *
               3. No
        """.trimIndent()

        assertEquals(
            listOf(
                ScreenLine("Bash command", framed = false),
                ScreenLine("Run the tax tests", framed = false),
                ScreenLine("npm test -- tax.spec.ts", framed = true),
                ScreenLine("This command requires approval", framed = false),
                ScreenLine("Do you want to proceed?", framed = false),
            ),
            choices.on(screen).panel,
        )
        assertEquals(emptyList<ScreenLine>(), choices.on(PERMISSION).panel, "no opening rule, no panel")
    }

    /** Claude Code 2.1.296's input box, as captured off a real pane: a past message above it also opens with the mark. */
    @Test
    fun `the words in the input box come back whole, and a past message above it is not one of them`() {
        val screen = """
            ❯ Totals drift by a cent. Please run the tests.
              Ran 1 shell command
            ──────────────────────────────── tax-rounding-mutable-babbage ─
            ❯ line one
              line two
            ────────────────────────────────────────────────────────────────
              ⏸ manual mode on
        """.trimIndent()

        assertEquals("line one\nline two", choices.on(screen).draft)
        val asDrawn = screen.replace("❯ line one", "❯ line one")
        assertEquals("line one\nline two", choices.on(asDrawn).draft, "the pane puts a no-break space after the mark")
        assertEquals("", choices.on(screen.replace("❯ line one\n  line two", "❯ ")).draft, "an empty box holds nothing")
        assertEquals("", choices.on(PERMISSION).draft, "a screen offering choices has no box to read")
    }

    @Test
    fun `the question above the choices comes back as the client wrote it`() {
        assertEquals("Do you want to proceed?", choices.on(PERMISSION).asked)
    }

    /** NOTHING FOUND IS AN ANSWER, and it does not mean nothing is pending. */
    @Test
    fun `a screen with no numbered choices offers nothing`() {
        val working = "⏺ Reading the file…\n  ⎿  412 lines"

        val offer = choices.on(working)

        assertFalse(offer.offering, "a working session is not offering a choice")
        assertEquals(emptyList<ScreenChoice>(), offer.choices)
        assertEquals("", offer.asked, "and there is no question to show above choices that are not there")
    }

    @Test
    fun `prose that opens with a number is prose`() {
        val offer = choices.on("⏺ Edited src/main.kt\n  ⎿  2 files changed, 14 insertions\n\n3 tests passed")

        assertFalse(
            offer.offering,
            "a number needs its own dot or bracket to be a choice, or every count on screen becomes a button",
        )
    }

    /** A pane that has scrolled still holds the tail of an older prompt above the live one. Pressing its
     *  "1." would answer something the person is not looking at. */
    @Test
    fun `when two prompts are on screen the choices are the last one's`() {
        val scrolled = """
            Do you want to proceed?
            ❯ 1. Yes
              2. No

            ⏺ Bash(git push)

            Do you want to proceed?
              1. Allow once
            ❯ 2. Always allow
              3. Deny
        """.trimIndent()

        val offer = choices.on(scrolled)

        assertEquals(
            listOf("Allow once", "Always allow", "Deny"),
            offer.choices.map { it.label },
            "the live prompt's words, not the one that scrolled past",
        )
        assertEquals(
            listOf(false, true, false),
            offer.choices.map { it.here },
            "and the pointer is the live prompt's too",
        )
    }

    /** The arm that caught the first rule. Keeping the lowest line per NUMBER left the scrolled prompt's
     *  third option behind as a button pressing a digit the live prompt does not offer. */
    @Test
    fun `a scrolled prompt with more options leaves none of them behind`() {
        val scrolled = """
            Do you want to proceed?
              1. Yes
              2. Yes, and don't ask again
            ❯ 3. No, and tell Claude what to do differently

            ⏺ Bash(git status)
              ⎿  clean

            Continue?
            ❯ 1. Keep going
              2. Stop
        """.trimIndent()

        val offer = choices.on(scrolled)

        assertEquals(listOf("Keep going", "Stop"), offer.choices.map { it.label })
        assertTrue(
            offer.choices.none { it.key == SessionKey.CHOICE_3 },
            "the old prompt's third option is not a button: the live prompt has no 3 to press",
        )
        assertEquals("Continue?", offer.asked, "and the question is the live prompt's")
    }

    /** SessionKey presses 1 to 9. A tenth option would be a button nothing can press, so it is not drawn
     *  as one; the person answers that screen in the terminal. */
    @Test
    fun `a tenth option is not offered as a choice`() {
        val many = (1..10).joinToString("\n") { "  $it. option $it" }

        val offer = choices.on(many)

        assertEquals(9, offer.choices.size, "nine is every key there is")
        assertEquals(SessionKey.CHOICE_9, offer.choices.last().key)
        assertTrue(offer.choices.none { it.label == "option 10" }, "the tenth is left for the terminal")
    }

    /** A reply that ends in a numbered list, above an idle input box, is a list the person reads, not a menu. */
    @Test
    fun `a numbered list in the last reply above the input box is not a menu`() {
        val idle = """
            ⏺ Two ways to go:

              1. Fix the parser
              2. Add a test

            ────────────────────────────────────────────────────────────────
            ❯
            ────────────────────────────────────────────────────────────────
        """.trimIndent()

        val offer = choices.on(idle)

        assertFalse(offer.offering, "the console must send what the person types, not draw buttons for a reply's list")
        assertEquals(emptyList<ScreenChoice>(), offer.choices)
    }

    @Test
    fun `a choice written with a bracket is a choice`() {
        val offer = choices.on("Pick one\n 1) Keep going\n 2) Stop here")

        assertEquals(listOf("Keep going", "Stop here"), offer.choices.map { it.label })
    }
}
