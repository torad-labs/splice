// The Kotlin compiler's own parser, for the laws that grade syntax rather than text.
//
// LIFETIME. One environment per test JVM, started by the first law that parses and kept until the JVM
// ends: starting one costs seconds, and it keeps nothing of the files it parsed, so every law shares it.
package splice.quality

import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPsiFactory

internal object KotlinPsi {
    /** From Kotlin 2.4 an environment asks its configuration for the compiler extensions, so an empty store of them is
     *  registered. */
    @OptIn(ExperimentalCompilerApi::class, CoreEnvironmentDeprecation::class, CompilerConfiguration.Internals::class)
    val psi: KtPsiFactory by lazy {
        val configuration = CompilerConfiguration().apply {
            extensionsStorage = CompilerPluginRegistrar.ExtensionStorage()
        }
        val environment = KotlinCoreEnvironment.createForProduction(
            Disposer.newDisposable("architecture-laws"),
            configuration,
            EnvironmentConfigFiles.JVM_CONFIG_FILES,
        )
        KtPsiFactory(environment.project, markGenerated = false)
    }

    /** [expr] with every wrapping pair of parentheses taken off, as syntax; a pair around nothing stays. */
    fun unwrapParens(expr: KtExpression): KtExpression {
        var current = expr
        while (current is KtParenthesizedExpression) {
            current = current.expression ?: return current
        }
        return current
    }
}
