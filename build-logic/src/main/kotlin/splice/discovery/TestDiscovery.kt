// V4-68, GRADLE PORT (restructure plan §6.3, row "tests are discovered") — a @Test method JUnit
// never DISCOVERED is a green suite with a hole in it. This file is the checker itself as pure
// Kotlin: no Gradle types anywhere below, so every rule here is provable against a fixture string
// or a @TempDir file (TestDiscoveryTest) rather than only against a build that happens to be
// configured correctly. splice.test-discovery.gradle.kts is the other half — it resolves the
// Gradle project model into the File/String arguments these functions take, and wires the result
// into a task.
//
// WHY THIS EXISTS. A @Test method whose body returns a non-Unit value is not discovered by JUnit:
// no failure, no skip, no warning, no line in any report. The suite is green, the XML is
// complete-looking, and the test has never run once in its life. Measured 2026-09-16, against the
// original bun checker this file replaces: daemon/head/src/test/kotlin/splice/head/
// HeadServerCapacityTest.kt declared four @Test methods and its own XML reported tests=3 — the
// fourth ends in held.await() inside `= runBlocking { ... }`, so the method returns a String, and
// it had never executed. Every gate leg reads what ran; nothing compared that against what was
// DECLARED until this wall.
//
// THE INSTRUMENT TRAP, measured while confirming the above, and the reason this wall anchors on
// the XML and never on the shape of the source. A naive scan for an expression-bodied @Test flags
// all FOUR methods in that class, because three of them end in a Unit-valued expression while the
// fourth does not — and kotlinx's TestResult is a typealias for Unit on the JVM, so
// `= runTest { }` is discovered and fine. A checker reasoning from syntax is wrong in BOTH
// directions: it accuses the innocent and can be fooled by the guilty. So the source here supplies
// only the DENOMINATOR (what was declared) and the XML supplies the OBSERVATION (what ran). The
// comparison is the whole check.
//
// DENOMINATOR, FROM KOTLIN TEST SOURCES. For every .kt file under a subproject's own
// src/test/kotlin (handed in by splice.test-discovery.gradle.kts, one directory per subproject —
// see the module-key note on silentModules below), each class is found by a string- and
// comment-aware scan (mask/bodyRange/classesIn), and its test methods are counted at MEMBER depth
// only (memberItems): a nested class's tests are its own, and a local function inside a test body
// is nobody's. That is what makes the count comparable to a per-class XML row.
//
// OBSERVATION, FROM JUNIT XML VIA THE JDK'S OWN PARSER. The original read
// gateway/<module>/build/test-results/test/*.xml with a hand-rolled attribute scanner because bun
// ships no XML parser; the JVM does, so this port reads each producer's DECLARED output
// (test.reports.junitXml.outputLocation, never a shared glob — splice.test-discovery.gradle.kts
// explains why the results directory is a mutually-destructive observation) with
// javax.xml.parsers.DocumentBuilderFactory instead. What survives the port UNCHANGED is the
// die-loudly contract: a document whose root lacks `name` or `tests` throws, naming the file,
// rather than returning an empty row that would read as "JUnit ran nothing" for a file that is
// merely unfamiliar (see parseJUnitXml).
//
// THE COMPARISON, BY NAME. A plain @Test method must appear by name among the class's XML testcases.
// A @ParameterizedTest, @RepeatedTest or @TestFactory method expands into cases JUnit names by their
// arguments or repetition, never by the method, so it cannot be matched by name: the class must show at
// least one case beyond its plain methods for each such method. Any number of cases passes, so no table
// of expected counts exists and a test that gains or loses a case never edits this file. A class with no
// XML at all needs a written reason (a test task disabled by configuration is a decision, but it is a
// decision someone must WRITE DOWN) - see silentModules.
//
// WHAT IT CANNOT SEE. A class that never compiles is not in any XML and not in this scan's
// dispositions unless its module is dispositioned. A test source set outside a subproject's own
// src/test/kotlin is not scanned. And a test that runs but asserts nothing is discovered, counted,
// and useless — this wall counts executions, it cannot judge them. The reverse drift — an XML row
// for a class that no longer exists in source — is reported by [census] and never failed: it is
// stale build output, not a hole in the suite.
package splice.discovery

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.util.regex.Pattern
import javax.xml.parsers.DocumentBuilderFactory

/** One test class found in source: the Gradle project path it lives under, its binary name with its
 *  package (`splice.head.Outer$Inner`), the path it was read from, and the test methods declared
 *  at member depth. [count] is what the comparison calls the DENOMINATOR. [expandingMethods] is the
 *  subset of [methods] declared `@ParameterizedTest`, `@RepeatedTest` or `@TestFactory`: JUnit names
 *  their cases by argument or repetition, so they are matched by presence of extra cases, not by name. */
data class TestClass(
    val module: String,
    val name: String,
    val path: String,
    val methods: List<String>,
    val expandingMethods: Set<String> = emptySet(),
) {
    val count: Int get() = methods.size
}

/** One class's row in a JUnit XML results directory: the root `tests` count and every `<testcase
 *  name>` — the comparison calls this the OBSERVATION. */
data class XmlRow(val count: Int, val names: Set<String>)

// Modules whose test task is disabled BY CONFIGURATION, so no XML can exist. The reason is the
// disposition; cite where the decision lives. PORT NOTE: the original keyed this by the directory
// name under gateway/ (e.g. "gateway/silentmodule"); this port keys it by GRADLE PROJECT PATH
// (e.g. ":daemon-head") instead, since the denominator now comes from each subproject's own
// src/test/kotlin directory rather than a MODULE_HOMES glob cut apart by path segment. Empty
// today: every declared subproject with Kotlin tests runs them.
val silentModules: Map<String, String> = emptyMap()

// ── the scanner: mask, bodyRange, memberItems, classesIn — ported faithfully from the original ──

/** The DENOMINATOR: what the Kotlin test sources DECLARE. A string- and comment-aware
 *  scan, and the I/O boundary that walks a module's test sources into it. */
object SourceScan {

    private val CLASS_DECL_PATTERN: Pattern = Pattern.compile("""\bclass\s+(\w+)""")

    // `package` is a hard keyword, so the first one in masked source is the file's own header.
    private val PACKAGE_PATTERN: Pattern = Pattern.compile("""\bpackage\s+([\w.]+)""")

    // Short and fully qualified Jupiter annotations each declare one method, including repetitions.
    // group(1) stays the annotation NAME and group(2) the function name; every annotation but Test expands into cases.
    private val MEMBER_ITEM_PATTERN: Pattern =
        Pattern.compile(
            """@(?:org\.junit\.jupiter\.(?:api|params)\.)?(Test|ParameterizedTest|RepeatedTest|TestFactory)\b""" +
                """|\bfun\s+(`[^`]+`|\w+)\s*\(""",
        )

    // The same shape read from the ORIGINAL text, where a backtick name is still spelled out.
    private val UNMASKED_FUN_PATTERN: Pattern = Pattern.compile("""\bfun\s+(`[^`\n]+`|\w+)\s*\(""")

    // The one counted annotation that is exactly one case.
    private const val PLAIN_ANNOTATION = "Test"

    // The JVM binary name of a nested class joins outer and inner with a dollar sign (Outer$Inner).
    private const val NESTED_CLASS_JOIN = "$"

    // The length of a block comment's opener and of its closer.
    private const val COMMENT_MARK = 2

    private const val RAW_QUOTE = "\"\"\""
    private const val MASKED = 'x'
    private const val BLANK = ' '

    // Where a declaration ENDS without a body: a blank line, or a line at COLUMN 0 that starts another
    // declaration. Column 0 is load-bearing — an indented `val`/`var` is a constructor parameter of
    // the very class being scanned, and treating it as a boundary would hide that class and its tests
    // from the denominator entirely, which is a silent miss rather than a loud one. (A nested
    // body-less declaration followed by an INDENTED declaration is the residual hole; no such shape
    // exists in the tree today, measured against the original: the fix removed exactly the 8 false
    // spikes classes and no real one.)
    private val DECL_END_PATTERN: Pattern =
        Pattern.compile("""\n[ \t]*\n|\n(?:@|class|object|interface|fun|enum|val|var)\b""")

    /** Blank every comment and string BODY, preserving length and newlines.
     *
     *  One scanner, not two: comments and strings both hide `class`/`fun`/braces from the structure
     *  scan, and a literal left intact is a false class — the original's first version reported
     *  classes named `Heads`, `per` and `name`, every one of them a phrase inside a triple-quoted JSON
     *  body, because Kotlin's TRIPLE-quoted strings were not recognised and `"""` was read as an empty
     *  string followed by another string. Length-preserving so offsets into the masked text still
     *  address the original. */
    internal fun mask(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val hidden = hiddenSpan(source, i)
            if (hidden == null) {
                out.append(source[i])
                i += 1
            } else {
                hidden.appendTo(out, source, i)
                i = hidden.stop
            }
        }
        return out.toString()
    }

    /** What [mask] hides from [at]: a backtick name, a comment, a raw string or a quoted literal. */
    private fun hiddenSpan(source: String, at: Int): HiddenSpan? = when {
        // Kotlin's backtick identifier — how the test names are spelled here. Its body is
        // masked, NOT scanned for quotes: an apostrophe inside a backtick name ("the
        // operator's servers...") read as a character literal would swallow the rest of the
        // line, braces and all, which is what made class bodies close early and counts read
        // as 1 in the original's own history.
        source[at] == '`' -> HiddenSpan(backtickEnd(source, at), MASKED)
        source.startsWith("//", at) -> HiddenSpan(source.indexOf('\n', at).takeIf { it >= 0 } ?: source.length, BLANK)
        source.startsWith("/*", at) -> HiddenSpan(blockCommentEnd(source, at), BLANK)
        source.startsWith(RAW_QUOTE, at) -> HiddenSpan(rawStringEnd(source, at), MASKED)
        source[at] == '"' || source[at] == '\'' -> HiddenSpan(minOf(skipQuoted(source, at), source.length), MASKED)
        else -> null
    }

    /** The index after the backtick that closes the one at [start], or the end of the source when it never closes. */
    private fun backtickEnd(source: String, start: Int): Int {
        val end = source.indexOf('`', start + 1)
        return if (end < 0) source.length else end + 1
    }

    /** The index after the block comment starting at [start], or the end of the source when it never closes. Kotlin's
     *  block comments nest, so the first closer ends only the innermost one. */
    private fun blockCommentEnd(source: String, start: Int): Int {
        var depth = 1
        var i = start + COMMENT_MARK
        while (i < source.length && depth > 0) {
            i += when {
                source.startsWith("/*", i) -> {
                    depth += 1
                    COMMENT_MARK
                }
                source.startsWith("*/", i) -> {
                    depth -= 1
                    COMMENT_MARK
                }
                else -> 1
            }
        }
        return i
    }

    /** Kotlin closes a raw string on the LAST three quotes of a run: `""""a""""` holds `"a"`.
     *  Closing on the first three left a stray quote that opened a string and hid a brace. */
    private fun rawStringEnd(source: String, start: Int): Int {
        val open = source.indexOf(RAW_QUOTE, start + RAW_QUOTE.length)
        if (open < 0) return source.length
        var close = open
        while (source.getOrNull(close + RAW_QUOTE.length) == '"') close += 1
        return close + RAW_QUOTE.length
    }

    /** A stretch of source [mask] replaces up to [stop], with [fill] everywhere but the newlines. */
    private class HiddenSpan(val stop: Int, private val fill: Char) {
        fun appendTo(out: StringBuilder, source: String, from: Int) {
            for (index in from until stop) out.append(if (source[index] == '\n') '\n' else fill)
        }
    }

    /** The index right after the `"`- or `'`-delimited literal starting at [start] (`source[start]` is
     *  the opening quote).
     *
     *  THE BUG THIS FIXES, measured 2026-09-21 against SharedQuirksLawTest (restructure PR 6):
     *  quality/architecture/src/test/kotlin/splice/quality/SharedQuirksLawTest.kt:163-165 reads
     *  `"found ${SharedQuirks.dialectModules(\n    map,\n).size} ..."` — legal Kotlin, since a `${}`
     *  template expression is parsed as ordinary code and a raw newline inside it is unremarkable. The
     *  ORIGINAL scan (stop at the first `"` OR the first `\n`, whichever comes first — carried from the
     *  bun checker this ported, and faithfully reproduced by the first version of this function) breaks
     *  at that embedded newline, resumes scanning as though OUTSIDE the string, and reads the `}` that
     *  closes the interpolation as a REAL closing brace — corrupting the depth count for every class
     *  after it in the file. The class itself still parses (its own `{`/`}` come before the corruption),
     *  but its member scan does not: three `@Test` methods declared, one counted (see
     *  TestDiscoveryTest's `THE MULTI-LINE INTERPOLATION BUG` arm for the red/green proof).
     *
     *  THE FIX tracks template-interpolation depth: once `${` is seen (only inside a `"`-string — a
     *  `'`-char literal never interpolates), `{`/`}` extend or close the interpolation instead of
     *  ending the scan, a raw newline inside it is ignored (this is exactly what makes it not end the
     *  string), and a nested `"`- or `'`-literal inside the interpolation recurses through this same
     *  function so a quote or brace INSIDE that nested literal is never mistaken for the interpolation's
     *  own boundary. Outside any interpolation the original's own newline-stops-the-scan safety net for
     *  a plain string is unchanged — a REAL unterminated string still stops at the next line. */
    private fun skipQuoted(source: String, start: Int): Int {
        val quote = source[start]
        var i = start + 1
        while (i < source.length) {
            val ch = source[i]
            when {
                ch == '\\' -> i += 2
                ch == quote -> return i + 1
                ch == '\n' -> return i
                quote == '"' && source.startsWith("\${", i) -> i = skipInterpolation(source, i + 2)
                else -> i += 1
            }
        }
        return source.length
    }

    /** The index after the `}` that closes a `${` whose body starts at [from], or the end when it never closes. */
    private fun skipInterpolation(source: String, from: Int): Int {
        var depth = 1
        var i = from
        while (i < source.length && depth > 0) {
            val ch = source[i]
            i = when {
                ch == '\\' -> i + 2
                ch == '{' -> {
                    depth += 1
                    i + 1
                }
                ch == '}' -> {
                    depth -= 1
                    i + 1
                }
                else -> nestedLiteralEnd(source, i) ?: (i + 1)
            }
        }
        return if (depth == 0) i else source.length
    }

    /** The index after a raw string or quoted literal opening at [at], or null when none opens there. */
    private fun nestedLiteralEnd(source: String, at: Int): Int? = when {
        source.startsWith(RAW_QUOTE, at) -> rawStringEnd(source, at)
        source[at] == '"' || source[at] == '\'' -> skipQuoted(source, at)
        else -> null
    }

    /** (open_brace_index, close_brace_index) of the declaration whose text starts at [start], or
     *  null. The brace must appear before the declaration ENDS, which is what the boundary scan
     *  ([DECL_END_PATTERN]) is for: a declaration with NO body — `data class Topology(val daemon:
     *  DaemonConfig, ...)` — is followed by the next class's `{`, and taking that one would make a
     *  constructor-only data class look like a test class holding its neighbour's tests. */
    internal fun bodyRange(masked: String, start: Int): Pair<Int, Int>? {
        val openAt = bodyOpen(masked, start) ?: return null
        return closing(masked, openAt)?.let { openAt to it }
    }

    /** The index of the brace that opens the body of the declaration at [start], or null when it ends without one.
     *  Parentheses are stepped over whole: a brace inside them is a default argument's lambda, not the body. One that
     *  closes what [start] did not open means [start] is inside an expression, where nothing is declared. */
    private fun bodyOpen(masked: String, start: Int): Int? {
        val boundary = DECL_END_PATTERN.matcher(masked)
        var i = start
        while (i < masked.length) {
            when (masked[i]) {
                '{' -> return i
                ')' -> return null
                '(' -> i = closing(masked, i) ?: return null
                '\n' -> if (boundary.region(i, masked.length).lookingAt()) return null
            }
            i += 1
        }
        return null
    }

    /** The index of the bracket that closes the brace or parenthesis at [openAt], or null when it never closes. */
    private fun closing(masked: String, openAt: Int): Int? {
        val open = masked[openAt]
        val close = if (open == '(') ')' else '}'
        var depth = 0
        for (i in openAt until masked.length) {
            if (masked[i] == open) depth += 1
            if (masked[i] == close) depth -= 1
            if (depth == 0) return i
        }
        return null
    }

    /** One test method declared at member depth: its [name], and whether the annotation that made it
     *  count expands into several cases (`@ParameterizedTest`, `@RepeatedTest`, `@TestFactory`),
     *  decided where it is read rather than re-derived later from the same source a second time. */
    data class Member(val name: String, val expands: Boolean)

    /** The names of the test methods declared at MEMBER depth of a class body.
     *
     *  A method counts when a supported Jupiter annotation precedes it at member depth: the
     *  fun that follows a pending annotation is the annotated one, so helper functions and local
     *  functions are not mistaken for tests. Nested classes are skipped wholesale — their members
     *  belong to them, and the XML reports them under their own qualified name.
     *
     *  Names are read from [original]: a backtick name is masked to x's in [masked], and the XML
     *  quotes the name, so the masked copy cannot supply it.
     *
     *  STICKY MATCHING, THE JVM WAY. The original anchors each probe at the current offset with a
     *  sticky (`y`) regex. `Matcher.region(i, end)` + `lookingAt()` is the JVM equivalent, but the
     *  default OPAQUE region bounds make `\b` see the region's start as if it were the start of the
     *  whole input — which would let `\bfun` match the "fun" inside an identifier like "myFunction"
     *  once the scan walks past its first letter. `useTransparentBounds(true)` restores the real
     *  surrounding characters for that check, matching what the sticky regex sees natively. */
    internal fun memberItems(original: String, masked: String): List<Member> = MemberScan(original, masked).run()

    /** One walk over a class body: brace depth decides what is a member, annotations arm the next `fun`. */
    private class MemberScan(private val original: String, private val masked: String) {
        private val items = mutableListOf<Member>()
        private var pending = 0
        private var pendingExpands = false
        private val memberMatcher = MEMBER_ITEM_PATTERN.matcher(masked).apply { useTransparentBounds(true) }
        private val unmaskedMatcher = UNMASKED_FUN_PATTERN.matcher(original).apply { useTransparentBounds(true) }

        fun run(): List<Member> {
            var depth = 0
            var i = 0
            while (i < masked.length) {
                when (masked[i]) {
                    '{' -> {
                        depth += 1
                        i += 1
                    }
                    '}' -> {
                        depth -= 1
                        i += 1
                    }
                    // inside a nested class or a function body — its members are its own, and a local
                    // fun in a test body is nobody's. Only brace depth is tracked there.
                    else -> i = if (depth > 0) i + 1 else step(i)
                }
            }
            return items
        }

        /** The offset the walk resumes from after probing for an annotation or a `fun` at [at]. */
        private fun step(at: Int): Int {
            memberMatcher.region(at, masked.length)
            if (!memberMatcher.lookingAt()) return at + 1
            // group(1) is the annotation NAME, which is the whole reason the pattern captures
            // it: the factory answer is read here, not by a second pass over the same text.
            val annotation = memberMatcher.group(1)
            if (annotation != null) arm(annotation) else declare(at)
            return memberMatcher.end()
        }

        private fun arm(annotation: String) {
            pending += 1
            if (annotation != PLAIN_ANNOTATION) pendingExpands = true
        }

        private fun declare(at: Int) {
            unmaskedMatcher.region(at, original.length)
            // Both alternations of MEMBER_ITEM_PATTERN carry the name in a group and group(1) was
            // null above, so group(2) participated: the elvis is the guard the compiler can carry,
            // and it fails loudly rather than skipping — a nameless match here would mean the
            // pattern changed under this scan, which is a missing denominator, not a missing name.
            val raw = (if (unmaskedMatcher.lookingAt()) unmaskedMatcher.group(1) else memberMatcher.group(2))
                ?: error("member scan matched a declaration with no name at offset $at")
            if (pending > 0) {
                items.add(Member(raw.trim('`'), pendingExpands))
                pending = 0
                pendingExpands = false
            }
        }
    }

    /** Every class in [source] that declares test methods, NESTED classes included. [module] and
     *  [path] only label the result ([TestClass.module], [TestClass.path]); neither is read back, so
     *  a fixture string exercises the identical code path a real file does (see TestDiscoveryTest).
     *
     *  A class is named by its package and every class around it (`splice.app.Outer$Inner`), because that
     *  is how JUnit writes the row it produces — measured against app's `inner class Heads` inside
     *  SetupCommandTest, which ran as SetupCommandTest$Heads. */
    fun classesIn(source: String, module: String, path: String): List<TestClass> {
        val masked = mask(source)
        val spans = classSpans(masked)
        val prefix = packagePrefix(source, masked)
        return spans.mapNotNull { span ->
            val body = (span.open + 1)..<span.close
            val members = memberItems(source.substring(body), masked.substring(body))
            if (members.isEmpty()) {
                null
            } else {
                TestClass(
                    module = module,
                    name = prefix + qualifiedName(span, spans),
                    path = path,
                    methods = members.map { it.name },
                    expandingMethods = members.filter { it.expands }.map { it.name }.toSet(),
                )
            }
        }
    }

    /** A class declaration's name and the offsets of its body's braces. */
    private class ClassSpan(val name: String, val open: Int, val close: Int) {
        fun encloses(other: ClassSpan): Boolean = open < other.open && other.close < close
    }

    /** Every class declaration in [masked] that has a body. */
    private fun classSpans(masked: String): List<ClassSpan> {
        val matcher = CLASS_DECL_PATTERN.matcher(masked)
        return generateSequence { if (matcher.find()) matcher else null }
            .mapNotNull { found ->
                bodyRange(masked, found.end())?.let { (open, close) -> ClassSpan(found.group(1), open, close) }
            }
            .toList()
    }

    /** The file's package and a dot, or nothing in the default package. Read from [source] where [masked] has it: a
     *  backtick segment is masked. */
    private fun packagePrefix(source: String, masked: String): String {
        val matcher = PACKAGE_PATTERN.matcher(masked)
        if (!matcher.find()) return ""
        return source.substring(matcher.start(1), matcher.end(1)).replace("`", "") + "."
    }

    /** [span]'s name, led by every class around it, outermost first (`Outer$Middle$Inner`): [spans] is in source order. */
    private fun qualifiedName(span: ClassSpan, spans: List<ClassSpan>): String =
        (spans.filter { it.encloses(span) } + span).joinToString(NESTED_CLASS_JOIN) { it.name }

    /** Every test class under [testSourceDir] (recursively), tagged with [module] — the I/O boundary
     *  around [classesIn]. Replaces the original's MODULE_HOMES glob: splice.test-discovery.gradle.kts
     *  hands in each subproject's own src/test/kotlin directory directly, so the module tag is
     *  supplied rather than cut out of a matched path. A missing directory (:console ships no Kotlin;
     *  a module with no tests yet) scans as empty, never an error — the next module's commit is what
     *  grows the denominator. */
    fun scanModuleSources(testSourceDir: File, module: String): List<TestClass> {
        if (!testSourceDir.isDirectory) return emptyList()
        return testSourceDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .flatMap { file -> classesIn(file.readText(), module, file.path) }
            .toList()
    }
}

// ── the observation: JUnit XML via the JDK's own DOM parser ──

/** The OBSERVATION: what JUnit's own XML reports RAN, read with the JDK's parser. */
object JUnitXml {

    /** The root element's `name` and `tests`, and the `name` of every `<testcase>` descendant. */
    data class ParsedJUnitXml(val rootName: String, val rootTests: Int, val testcaseNames: List<String>)

    // JUnit's display name for a method is "name(ParamTypes)": "()" with none, "(Path)" or "(TestInfo, Path)" when the
    // method takes injected parameters. Exactly that one trailing group is the signature; a backtick name that itself
    // holds parentheses keeps them.
    private val SIGNATURE_SUFFIX: Regex = Regex("""\([^()]*\)$""")

    // Configured once: DOCTYPE declarations are refused so a JUnit XML report — build output this
    // same module just wrote — is never parsed with external entity resolution on by default, a bad
    // habit not worth forming even for a trusted file. Each call below asks the factory for its own
    // fresh DocumentBuilder, which is the documented, non-thread-shared way to use it.
    private val DOCUMENT_BUILDER_FACTORY: DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }

    /** [xml]'s root `name`/`tests` and every `<testcase name>`, read with the JDK's own parser rather
     *  than the original's hand-rolled attribute scanner — bun ships no XML parser and the JVM does,
     *  so the reason for a local reader disappears in this port. What does NOT disappear is the
     *  die-loudly contract: a root missing `name` or `tests` throws, naming [sourceName], rather than
     *  falling back to a stem or returning an empty row that would read as "JUnit ran nothing" for a
     *  document that is merely unfamiliar. A document the parser itself cannot read throws its own
     *  SAXException/IOException, which is the same contract by construction. */
    fun parseJUnitXml(xml: String, sourceName: String): ParsedJUnitXml {
        val missing = "$sourceName: JUnit XML root is missing name/tests; this reader dies loudly on a " +
            "document it cannot trust rather than return an empty row for it"
        val root = DOCUMENT_BUILDER_FACTORY.newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
            .documentElement ?: error(missing)
        val name = attribute(root, "name") ?: error(missing)
        val testsRaw = attribute(root, "tests") ?: error(missing)
        val tests = testsRaw.toIntOrNull()
            ?: error("$sourceName: JUnit XML root's tests=\"$testsRaw\" is not an integer")
        val testcaseNames = mutableListOf<String>()
        val nodes = root.getElementsByTagName("testcase")
        for (idx in 0 until nodes.length) {
            // Read the attribute through Node's own map rather than casting to Element:
            // getElementsByTagName yields elements BY CONTRACT, so casting the node could only ever be an
            // unchecked assertion of what the API already guarantees, and an absent `name` reads
            // as the same empty string either way.
            val caseName = nodes.item(idx).attributes?.getNamedItem("name")?.nodeValue.orEmpty()
            testcaseNames.add(caseName.replace(SIGNATURE_SUFFIX, ""))
        }
        return ParsedJUnitXml(name, tests, testcaseNames)
    }

    private fun attribute(element: Element, key: String): String? = element.getAttribute(key).ifBlank { null }

    /** [parseJUnitXml] over a real file — the I/O boundary. */
    fun parseJUnitXml(file: File): ParsedJUnitXml = parseJUnitXml(file.readText(), file.path)

    /** The class name, package included, and [XmlRow] one JUnit XML document describes. */
    fun xmlRowFrom(xml: String, sourceName: String): Pair<String, XmlRow> {
        val parsed = parseJUnitXml(xml, sourceName)
        return parsed.rootName to XmlRow(parsed.rootTests, parsed.testcaseNames.toSet())
    }

    /** [xmlRowFrom] over a real file — the I/O boundary. */
    fun xmlRowFrom(file: File): Pair<String, XmlRow> = xmlRowFrom(file.readText(), file.path)

    /** Every module's XML rows, merged across every Test task's own output directory — a module can
     *  have more than one producer (:app's codeModePackagedTest and codeModeReferenceTest run their
     *  classes alongside the module's normal `test` task, each into its OWN junitXml.outputLocation).
     *  A class name observed by more than one producer keeps the LOWER observed count and the UNION of
     *  testcase names: a discovery regression unique to either producer still reds instead of being
     *  silently masked by the other producer's row for the same class. */
    fun scanModuleXml(xmlDirs: List<File>): Map<String, XmlRow> {
        val merged = mutableMapOf<String, XmlRow>()
        for (dir in xmlDirs) {
            for ((name, row) in scanXmlDirectory(dir)) {
                val existing = merged[name]
                merged[name] =
                    if (existing == null) row else XmlRow(minOf(existing.count, row.count), existing.names + row.names)
            }
        }
        return merged
    }

    /** Every per-class row under a single directory — one Test task's own junitXml.outputLocation,
     *  one document per class. */
    private fun scanXmlDirectory(xmlDir: File): Map<String, XmlRow> {
        val files = xmlDir.takeIf { it.isDirectory }
            ?.listFiles { candidate -> candidate.isFile && candidate.extension == "xml" }
            ?.sortedBy { it.path }
            ?: emptyList()
        return files.associate { xmlRowFrom(it) }
    }
}

private const val STATUS_WIDTH = 20
private const val MODULE_WIDTH = 26
private const val CLASS_WIDTH = 80

// ── the comparison ──

/** The COMPARISON: the denominator against the observation, as problems, as a census, and
 *  as the one line the task prints when it is green. */
object TestDiscovery {

    /** Every problem between [classes] (the denominator) and [xmlByModule] (the observation, module ->
     *  class name -> row), by name; empty means green. [moduleDispositions] defaults to the real
     *  [silentModules] table above but is a parameter, never module-level mutable state, so a test can
     *  supply its own (see TestDiscoveryTest). */
    fun audit(
        classes: List<TestClass>,
        xmlByModule: Map<String, Map<String, XmlRow>>,
        moduleDispositions: Map<String, String> = silentModules,
    ): List<String> {
        vacuous(classes, xmlByModule)?.let { return listOf(it) }
        return classes.flatMap { problemsOf(it, xmlByModule, moduleDispositions) }
    }

    /** Why there is nothing to compare, or null when there is. */
    private fun vacuous(classes: List<TestClass>, xmlByModule: Map<String, Map<String, XmlRow>>): String? = when {
        classes.isEmpty() ->
            "no test class with a @Test method was parsed from any subproject's src/test/kotlin; " +
                "refusing to pass vacuously, because a green over an empty denominator is the " +
                "very signal this wall exists to distrust"
        xmlByModule.values.all { it.isEmpty() } ->
            "no JUnit XML found under any subproject's test-results directory; a checker " +
                "reading an empty results directory is the bug it is hunting; verifyTestDiscovery " +
                "depends on every Test task, so an empty read here means that dependency itself " +
                "broke"
        else -> null
    }

    private fun problemsOf(
        testClass: TestClass,
        xmlByModule: Map<String, Map<String, XmlRow>>,
        moduleDispositions: Map<String, String>,
    ): List<String> {
        val moduleRows = xmlByModule[testClass.module].orEmpty()
        if (moduleRows.isEmpty()) return listOfNotNull(silentModule(testClass, moduleDispositions[testClass.module]))
        val row = moduleRows[testClass.name]
            ?: return listOf(
                "${testClass.module}: ${testClass.name} declares ${testClass.count} test " +
                    "method(s) and produced NO XML row: JUnit never ran the class",
            )
        return listOfNotNull(notDiscovered(testClass, row))
    }

    /** A module with no XML at all is a problem unless a disposition WRITES DOWN why its test task is silent. */
    private fun silentModule(testClass: TestClass, reason: String?): String? = when {
        reason == null ->
            "${testClass.module}: ${testClass.name} declares ${testClass.count} test " +
                "method(s) but the module produced NO XML at all: either its tests " +
                "never ran or its test task is disabled; disposition the module with a reason"
        reason.isBlank() ->
            "${testClass.module}: module disposition carries NO reason; an " +
                "undispositioned silence is exactly what this wall refuses"
        else -> null
    }

    /** The class's problem when JUnit did not run everything it declares, or null. A plain method must be
     *  among the XML testcase names; each expanding method must account for one case beyond the plain ones. And no
     *  Test task may run fewer cases than the class declares: [row] holds the lowest count, so a task that dropped a
     *  test is caught even when another task's XML supplies the name. */
    private fun notDiscovered(testClass: TestClass, row: XmlRow): String? {
        val plain = testClass.methods.filter { it !in testClass.expandingMethods }
        val missing = plain.filter { it !in row.names }
        val expanding = testClass.methods.filter { it in testClass.expandingMethods }
        val casesBeyondPlain = row.count - (plain.size - missing.size)
        val expansionLost = expanding.isNotEmpty() && casesBeyondPlain < expanding.size
        val short = row.count < testClass.count
        if (missing.isEmpty() && !short) return null
        val never = missing + if (expansionLost) expanding else emptyList()
        val what = if (never.isEmpty()) {
            "every name is in some Test task's XML, but one task ran fewer"
        } else {
            "never ran: ${never.joinToString(", ")}"
        }
        return "NOT DISCOVERED: ${testClass.module}:${testClass.name} declares ${testClass.count} test " +
            "method(s), the XML reports ${row.count}; $what (${testClass.path})"
    }

    // ── the census (the --report verb, ported as a function instead of a CLI arm) ──

    /** Every declared class against its observed XML count, ordered by module then name, followed by
     *  every XML row with no class in source (STALE-XML — reported, never failed; see WHAT IT CANNOT
     *  SEE in the file header). Returns the report as text instead of writing to stdout, so it stays a
     *  pure function the plugin task can print, log, or write to a file. */
    fun census(
        classes: List<TestClass>,
        xmlByModule: Map<String, Map<String, XmlRow>>,
    ): String {
        val lines = classes.sortedWith(compareBy({ it.module }, { it.name })).map { testClass ->
            val row = xmlByModule[testClass.module]?.get(testClass.name)
            censusRow(
                censusMark(testClass, row),
                testClass.module,
                testClass.name,
                "declared=${testClass.count} xml=${row?.count ?: "none"}",
            )
        }
        return "tests-are-discovered: ${classes.size} test class(es) parsed from source\n" +
            lines.joinToString("") + staleRows(classes, xmlByModule)
    }

    private fun censusMark(testClass: TestClass, row: XmlRow?): String = when {
        row == null -> "NO-XML"
        notDiscovered(testClass, row) != null -> "SHORT"
        else -> "OK"
    }

    private fun censusRow(status: String, module: String, name: String, tail: String): String =
        "  ${status.padEnd(STATUS_WIDTH)} ${module.padEnd(MODULE_WIDTH)} ${name.padEnd(CLASS_WIDTH)} $tail\n"

    private fun staleRows(classes: List<TestClass>, xmlByModule: Map<String, Map<String, XmlRow>>): String {
        val known = classes.map { "${it.module} ${it.name}" }.toSet()
        return xmlByModule.flatMap { (module, entries) -> entries.keys.map { module to it } }
            .filterNot { "${it.first} ${it.second}" in known }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("") { (module, name) -> censusRow("STALE-XML", module, name, "(no class in source)") }
    }

    /** The one-line census verifyTestDiscovery prints on success: total classes scanned, total
     *  @Test/@ParameterizedTest methods declared, and total testcases observed in XML (observed can
     *  exceed declared when a disposition covers a legitimate expansion — [audit] already proved
     *  that's fine before this line ever prints). */
    fun summaryLine(classes: List<TestClass>, xmlByModule: Map<String, Map<String, XmlRow>>): String {
        val declared = classes.sumOf { it.count }
        val observed = classes.sumOf { xmlByModule[it.module]?.get(it.name)?.count ?: 0 }
        return "tests-are-discovered: ${classes.size} class(es), $declared declared, $observed observed"
    }
}
