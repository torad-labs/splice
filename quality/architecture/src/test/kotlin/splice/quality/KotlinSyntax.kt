// NEW: the Kotlin compiler's own parser and lexer, shared by the laws that read a source as syntax rather than as text.
// Konsist already brings the compiler onto the test runtime classpath, so nothing is added there.
package splice.quality

import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KotlinLexer
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiFactory

internal object KotlinSyntax {
    private val PROSE = setOf(
        KtTokens.EOL_COMMENT,
        KtTokens.BLOCK_COMMENT,
        KtTokens.DOC_COMMENT,
        KtTokens.SHEBANG_COMMENT,
        KtTokens.OPEN_QUOTE,
        KtTokens.CLOSING_QUOTE,
        KtTokens.REGULAR_STRING_PART,
        KtTokens.ESCAPE_SEQUENCE,
        KtTokens.CHARACTER_LITERAL,
    )

    /** Started once. From Kotlin 2.4 an environment asks its configuration for the compiler extensions, so an empty
     *  store of them is registered. */
    @OptIn(ExperimentalCompilerApi::class, CoreEnvironmentDeprecation::class, CompilerConfiguration.Internals::class)
    private val psi: KtPsiFactory by lazy {
        val configuration = CompilerConfiguration().apply {
            extensionsStorage = CompilerPluginRegistrar.ExtensionStorage()
        }
        val environment = KotlinCoreEnvironment.createForProduction(
            Disposer.newDisposable("kotlin-syntax-laws"),
            configuration,
            EnvironmentConfigFiles.JVM_CONFIG_FILES,
        )
        KtPsiFactory(environment.project, markGenerated = false)
    }

    fun parse(name: String, source: String): KtFile = psi.createFile(name, source)

    /** [source] with its comments and the text of its literals blanked, offsets and newlines kept. The expression
     *  inside a string template is code, so it stays. */
    fun codeOnly(source: String): String {
        val out = StringBuilder(source)
        val lexer = KotlinLexer()
        lexer.start(source)
        while (lexer.tokenType != null) {
            if (lexer.tokenType in PROSE) blank(out, lexer.tokenStart, lexer.tokenEnd)
            lexer.advance()
        }
        return out.toString()
    }

    private fun blank(out: StringBuilder, from: Int, until: Int) {
        for (i in from until until) if (out[i] != '\n') out.setCharAt(i, ' ')
    }
}
