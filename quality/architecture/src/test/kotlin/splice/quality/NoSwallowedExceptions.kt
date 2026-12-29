// Zero-swallowed-exception architecture analyzer (Phase 1B).
//
// Parses Kotlin sources with the compiler's own PSI (never regex-over-braces) so comments, string
// fixtures (e.g. SafeFailureRenderLawTest), nested blocks, and value-position `try` expressions are
// graded by exact syntax. Enforces three invariants:
//   1. quality/detekt/detekt.yml keeps SwallowedException (active, ignoredExceptionTypes: [],
//      allowedExceptionNameRegex: '^$'), EmptyCatchBlock (active, allowedExceptionNameRegex: '^$'),
//      and both rules inside style.ForbiddenSuppress.rules.
//   2. Every catch clause across JVM and native main/test, testFixtures, build-logic, and quality names and
//      genuinely consumes its caught throwable — rejecting `_`/`ignore*`/`expected*` names, empty
//      or comment-only bodies, and disguised no-ops (`val _ = e`, `e.let {}`, `Unit.also { e }`,
//      `run { e }`, bare discarded `e`/`e.message`/`e.toString()`/`e.hashCode()`/`e.javaClass`,
//      or an unused local `val x = e`).
//   3. Zero uses of `Cancellables.discard(...)` anywhere in Kotlin sources: no call on it, on an alias of
//      Cancellables or on a runCatching result, and no import of the function itself.
package splice.quality

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtContainerNodeForControlStructureBody
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtDoubleColonExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtStringTemplateEntry
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.KtWhenConditionWithExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import java.io.File

internal object NoSwallowedExceptions {
    const val DETEKT_CONFIG_PATH: String = "quality/detekt/detekt.yml"

    private val PURE_THROWABLE_MEMBERS = setOf(
        "message",
        "localizedMessage",
        "cause",
        "javaClass",
        "stackTrace",
        "suppressed",
        "suppressedExceptions",
    )
    private val PURE_THROWABLE_CALLS = setOf(
        "toString",
        "hashCode",
        "stackTraceToString",
        "getMessage",
        "getLocalizedMessage",
        "getCause",
        "getStackTrace",
    )
    private val NOOP_SCOPE_CALLS = setOf("let", "also")
    private val SOURCE_SETS = listOf("src/main", "src/test", "src/testFixtures", "src/linuxX64Main", "src/linuxX64Test")

    /** Every Kotlin source file across all mapped modules (including Kotlin/Native) and build-logic. */
    fun allKotlinFiles(map: ProjectMap): List<File> {
        val roots = mutableListOf<File>()
        for (module in map.modules.sorted()) {
            val moduleDir = map.dir(module)
            for (sourceSet in SOURCE_SETS) {
                val dir = File(moduleDir, sourceSet)
                if (dir.isDirectory) roots += dir
            }
        }
        val buildLogicSrc = File(map.root, "build-logic/src")
        if (buildLogicSrc.isDirectory) roots += buildLogicSrc
        return roots.flatMap { root ->
            root.walkTopDown()
                .onEnter { it.name != "build" && it.name != ".gradle" }
                .filter { it.isFile && (it.extension == "kt" || it.extension == "kts") }
                .sortedBy { it.path }
                .toList()
        }.distinctBy { it.canonicalPath }.sortedBy { it.path }
    }

    /** Scan a single Kotlin source string; returns human-readable violation lines naming [rel]:line. */
    fun scanSource(rel: String, source: String): List<String> {
        if (!source.contains("catch") && !source.contains("discard")) return emptyList()
        val file = KotlinSyntax.parse(rel, source)
        val violations = mutableListOf<String>()
        violations += scanDiscardCalls(rel, source, file)
        for (catchClause in PsiTreeUtil.findChildrenOfType(file, KtCatchClause::class.java)) {
            violations += inspectCatch(rel, source, catchClause)
        }
        return violations
    }

    /** An import of the function itself is refused where it stands: whatever name it binds, only a use of it needs the
     *  import. */
    private fun scanDiscardCalls(rel: String, source: String, file: KtFile): List<String> {
        val holders = setOf("Cancellables") + importsOf(file, ".Cancellables").mapNotNull { it.aliasName }
        val calls = PsiTreeUtil.findChildrenOfType(file, KtCallExpression::class.java)
            .filter { isForbiddenDiscardCall(it, holders) }
        return (importsOf(file, ".Cancellables.discard") + calls).map { use ->
            val line = KotlinText.lineOf(source, use.textOffset)
            "$rel:$line: forbidden Cancellables.discard(...) — use HandledFailures.recordResult(...)"
        }
    }

    private fun importsOf(file: KtFile, suffix: String): List<KtImportDirective> =
        file.importDirectives.filter { it.importedFqName?.let { name -> ".$name".endsWith(suffix) } == true }

    private fun isForbiddenDiscardCall(call: KtCallExpression, holders: Set<String>): Boolean {
        if (call.calleeExpression?.text != "discard") return false
        val dot = call.parent as? KtDotQualifiedExpression ?: return false
        val receiver = dot.receiverExpression.text
        return receiver.substringAfterLast('.').trim() in holders || receiver.contains("runCatching")
    }

    private fun inspectCatch(rel: String, source: String, clause: KtCatchClause): List<String> {
        val line = KotlinText.lineOf(source, clause.textOffset)
        val name = clause.catchParameter?.name
        val body = clause.catchBody
        return when {
            name == null || isIgnoredName(name) ->
                listOf("$rel:$line: swallowed catch parameter '${name ?: "<missing>"}'")
            body == null || (body is KtBlockExpression && body.statements.isEmpty()) ->
                listOf("$rel:$line: empty or comment-only catch block for '$name'")
            else -> inspectCatchBody(rel, line, body, name)
        }
    }

    private fun inspectCatchBody(rel: String, line: Int, body: KtExpression, name: String): List<String> {
        val disguised = DisguisedNoOpDetector.find(body, name)
        return when {
            disguised.isNotEmpty() ->
                disguised.map { detail -> "$rel:$line: disguised no-op in catch ($name): $detail" }
            !CatchConsumption.isConsumed(body, name) ->
                listOf("$rel:$line: catch parameter '$name' is not genuinely consumed")
            else -> emptyList()
        }
    }

    private fun isIgnoredName(name: String): Boolean =
        name == "_" ||
            name.startsWith("ignore", ignoreCase = true) ||
            name.startsWith("expected", ignoreCase = true)

    internal fun unwrapParens(expr: KtExpression): KtExpression {
        var current = expr
        while (current is KtParenthesizedExpression) {
            current = current.expression ?: return current
        }
        return current
    }

    internal fun isPureExceptionExpression(expr: KtExpression, name: String): Boolean =
        when (val inner = unwrapParens(expr)) {
            is KtNameReferenceExpression -> inner.getReferencedName() == name
            is KtDotQualifiedExpression -> isPureMemberAccess(inner.receiverExpression, inner.selectorExpression, name)
            is KtSafeQualifiedExpression -> isPureMemberAccess(inner.receiverExpression, inner.selectorExpression, name)
            else -> false
        }

    private fun isPureMemberAccess(receiver: KtExpression, selector: KtExpression?, name: String): Boolean {
        if (!isPureExceptionExpression(receiver, name)) return false
        return when (selector) {
            is KtNameReferenceExpression -> selector.getReferencedName() in PURE_THROWABLE_MEMBERS
            is KtCallExpression ->
                selector.calleeExpression?.text in PURE_THROWABLE_CALLS && selector.valueArguments.isEmpty()
            else -> false
        }
    }

    internal fun isEmptyScopeCallOn(expr: KtExpression, name: String): Boolean {
        val dot = unwrapParens(expr) as? KtDotQualifiedExpression
        val receiver = dot?.let { unwrapParens(it.receiverExpression) as? KtNameReferenceExpression }
        val call = dot?.selectorExpression as? KtCallExpression
        val matchesTarget = receiver?.getReferencedName() == name && call?.calleeExpression?.text in NOOP_SCOPE_CALLS
        val body = if (matchesTarget) call?.let(::singleLambdaBody) else null
        return body != null && body.statements.isEmpty()
    }

    internal fun isNoOpWrapperCall(expr: KtExpression, name: String): Boolean {
        val inner = unwrapParens(expr)
        return isUnitScopeWrapper(inner, name) || isRunWrapper(inner, name)
    }

    private fun isUnitScopeWrapper(expr: KtExpression, name: String): Boolean {
        val dot = expr as? KtDotQualifiedExpression
        val call = dot?.selectorExpression as? KtCallExpression
        val matchesUnitScope = dot != null &&
            unwrapParens(dot.receiverExpression).text == "Unit" &&
            call?.calleeExpression?.text in NOOP_SCOPE_CALLS
        val only = if (matchesUnitScope) call?.let(::singleLambdaBody)?.statements?.singleOrNull() else null
        return only != null && isPureExceptionExpression(only, name)
    }

    private fun isRunWrapper(expr: KtExpression, name: String): Boolean {
        val call = expr as? KtCallExpression ?: return false
        val isBareRun = call.calleeExpression?.text == "run" && call.parent !is KtDotQualifiedExpression
        val only = if (isBareRun) singleLambdaBody(call)?.statements?.singleOrNull() else null
        return only != null && isPureExceptionExpression(only, name)
    }

    internal fun singleLambdaBody(call: KtCallExpression): KtBlockExpression? {
        val lambdaArg = call.lambdaArguments.singleOrNull()
        val expr = lambdaArg?.getLambdaExpression()
            ?: call.valueArguments.singleOrNull()?.getArgumentExpression() as? KtLambdaExpression
        return expr?.bodyExpression
    }

    internal fun isStatementDiscarded(stmt: KtExpression): Boolean {
        val block = stmt.parent as? KtBlockExpression ?: return false
        return block.statements.lastOrNull() !== stmt || !PsiValuePosition.isBlockValue(block)
    }
}

internal object PsiValuePosition {
    private val SCOPE_CALLS = setOf("let", "also", "run")

    fun isBlockValue(block: KtBlockExpression): Boolean = when (val parent = block.parent) {
        is KtCatchClause -> isParentExpressionValue(parent.parent as? KtTryExpression)
        is KtTryExpression -> isExpressionValue(parent)
        is KtFunctionLiteral -> (parent.parent as? KtLambdaExpression)?.let(::isLambdaResultUsed) ?: false
        else -> isControlBranchValue(parent)
    }

    private fun isLambdaResultUsed(lambda: KtLambdaExpression): Boolean {
        val call = enclosingCall(lambda) ?: return true
        val callee = call.calleeExpression?.text
        val callExpr: KtExpression = (call.parent as? KtDotQualifiedExpression) ?: call
        return when {
            callee == "also" -> false
            callee in SCOPE_CALLS -> isExpressionValue(callExpr)
            else -> true
        }
    }

    /** The call [lambda] is an argument of. */
    fun enclosingCall(lambda: KtLambdaExpression): KtCallExpression? = when (val parent = lambda.parent) {
        is KtLambdaArgument -> parent.parent as? KtCallExpression
        is KtValueArgument -> parent.parent?.parent as? KtCallExpression
        else -> null
    }

    fun isExpressionValue(expr: KtExpression): Boolean = when (val parent = expr.parent) {
        is KtReturnExpression, is KtThrowExpression, is KtValueArgument, is KtStringTemplateEntry -> true
        is KtParenthesizedExpression -> isExpressionValue(parent)
        is KtProperty -> parent.name != "_"
        is KtNamedFunction -> !parent.hasBlockBody()
        is KtBlockExpression -> parent.statements.lastOrNull() === expr && isBlockValue(parent)
        else -> isCompoundExpressionValue(parent)
    }

    private fun isCompoundExpressionValue(parent: PsiElement?): Boolean = when (parent) {
        is KtBinaryExpression -> parent.operationToken == KtTokens.EQ || isExpressionValue(parent)
        is KtDotQualifiedExpression, is KtSafeQualifiedExpression -> isExpressionValue(parent as KtExpression)
        else -> isControlBranchValue(parent)
    }

    private fun isControlBranchValue(parent: PsiElement?): Boolean = when (parent) {
        is KtContainerNodeForControlStructureBody -> isParentExpressionValue(parent.parent as? KtExpression)
        is KtWhenEntry -> isParentExpressionValue(parent.parent as? KtWhenExpression)
        else -> false
    }

    private fun isParentExpressionValue(owner: KtExpression?): Boolean =
        owner != null && isExpressionValue(owner)
}

internal object DisguisedNoOpDetector {
    fun find(body: KtExpression, name: String): List<String> {
        val statements = collectStatements(body)
        return statements
            .filter { LocalBindings.of(it, body, name) == null }
            .mapNotNull { classifyStatement(it, name) }
    }

    private fun collectStatements(body: KtExpression): List<KtExpression> {
        if (body !is KtBlockExpression) return listOf(body)
        val blocks = listOf(body) + PsiTreeUtil.findChildrenOfType(body, KtBlockExpression::class.java)
        return blocks.flatMap { it.statements }
    }

    private fun classifyStatement(stmt: KtExpression, name: String): String? = when {
        isUnderscoreDiscardOf(stmt, name) -> "`${stmt.text.trim()}` discards '$name' into `_`"
        NoSwallowedExceptions.isEmptyScopeCallOn(stmt, name) ->
            "`${stmt.text.trim()}` invokes an empty scope lambda on '$name'"
        NoSwallowedExceptions.isStatementDiscarded(stmt) -> classifyDiscardedStatement(stmt, name)
        else -> null
    }

    private fun isUnderscoreDiscardOf(stmt: KtExpression, name: String): Boolean {
        val prop = stmt as? KtProperty ?: return false
        val init = prop.initializer
        return prop.name == "_" && init != null && NoSwallowedExceptions.isPureExceptionExpression(init, name)
    }

    private fun classifyDiscardedStatement(stmt: KtExpression, name: String): String? = when {
        NoSwallowedExceptions.isPureExceptionExpression(stmt, name) ->
            "`${stmt.text.trim()}` evaluates and discards '$name'"
        NoSwallowedExceptions.isNoOpWrapperCall(stmt, name) ->
            "`${stmt.text.trim()}` wraps '$name' in a discarded no-op block"
        else -> null
    }
}

/** What a name stands for at one place in a body, as Kotlin's scopes decide it. */
internal object LocalBindings {
    /** The nearest declaration of [name] around [node] inside [body], or null when the name still means what it means
     *  outside [body]: the catch parameter, or the scope lambda's. */
    fun of(node: PsiElement, body: KtExpression, name: String): KtNamedDeclaration? {
        var from = node
        while (from !== body) {
            val scope = from.parent
            declaredIn(scope, from).lastOrNull { it.name == name }?.let { return it }
            from = scope
        }
        return null
    }

    /** What [scope] declares that is visible from its child [from]. A local is visible after its own statement only, so
     *  the `e` of `val e = e` is still the outer one. */
    private fun declaredIn(scope: PsiElement, from: PsiElement): List<KtNamedDeclaration> = when (scope) {
        is KtBlockExpression -> scope.statements.takeWhile { it !== from }.flatMap(::locals)
        is KtClassBody -> scope.properties.filter { it !== from }
        is KtForExpression ->
            if (from is KtContainerNodeForControlStructureBody) names(scope.loopParameter) else emptyList()
        is KtWhenExpression -> listOfNotNull(scope.subjectVariable).filter { it !== from }
        is KtCatchClause -> names(scope.catchParameter)
        is KtDeclarationWithBody -> scope.valueParameters.flatMap(::names)
        else -> emptyList()
    }

    private fun locals(statement: KtExpression): List<KtNamedDeclaration> = when (statement) {
        is KtProperty -> listOf(statement)
        is KtDestructuringDeclaration -> statement.entries
        else -> emptyList()
    }

    private fun names(parameter: KtParameter?): List<KtNamedDeclaration> =
        parameter?.destructuringDeclaration?.entries ?: listOfNotNull(parameter)
}

internal object CatchConsumption {
    private val ASSIGNMENT_TOKENS = setOf(KtTokens.EQ, KtTokens.PLUSEQ, KtTokens.MINUSEQ)
    private val PURE_INSPECTION_CALLS = setOf("toString", "hashCode", "stackTraceToString", "equals")
    private val SCOPE_CALLS = setOf("let", "also")

    private enum class StepResult { CONSUMED, NOT_CONSUMED, CONTINUE }

    /** Whether [body] genuinely uses [name]: as the body was given it, or as the local [binding] declares it. */
    fun isConsumed(body: KtExpression, name: String, binding: KtProperty? = null): Boolean {
        val refs = PsiTreeUtil.findChildrenOfType(body, KtNameReferenceExpression::class.java)
            .filter { it.getReferencedName() == name }
            .filterNot { isSelectorOfDot(it) }
            .filter { LocalBindings.of(it, body, name) === binding }
            // Only a use after the declaration counts, so a chain of copies moves forward and ends.
            .filter { binding == null || it.textOffset >= binding.textRange.endOffset }
        return refs.any { isReferenceConsumed(it, body) }
    }

    private fun isSelectorOfDot(ref: KtNameReferenceExpression): Boolean {
        val dot = ref.parent as? KtDotQualifiedExpression
        val safe = ref.parent as? KtSafeQualifiedExpression
        return dot?.selectorExpression === ref || safe?.selectorExpression === ref
    }

    private fun isReferenceConsumed(ref: KtNameReferenceExpression, body: KtExpression): Boolean {
        var current: PsiElement = ref
        while (true) {
            when (classifyParentStep(current, current.parent, body)) {
                StepResult.CONSUMED -> return true
                StepResult.NOT_CONSUMED -> return false
                StepResult.CONTINUE -> current = current.parent ?: return false
            }
        }
    }

    private fun classifyParentStep(current: PsiElement, parent: PsiElement?, body: KtExpression): StepResult = when {
        parent is KtThrowExpression || parent is KtReturnExpression -> StepResult.CONSUMED
        parent is KtValueArgument -> boolStep(!isNoOpArgOwner(parent, current))
        parent is KtProperty -> boolStep(isPropertyBindingConsumed(parent, body))
        parent is KtBinaryExpression && parent.operationToken in ASSIGNMENT_TOKENS -> boolStep(parent.right === current)
        else -> classifyReceiverOrBranchStep(current, parent)
    }

    private fun classifyReceiverOrBranchStep(current: PsiElement, parent: PsiElement?): StepResult = when {
        isReceiverOf(current, parent) -> stepQualifiedReceiver(selectorOf(parent))
        parent is KtContainerNode && parent.parent is KtIfExpression ->
            boolStep(isBranchingActive(parent.parent as KtIfExpression))
        isWhenSubjectOrCondition(current, parent) -> boolStep(isOwningWhenActive(parent))
        else -> classifyTailOrWrapperStep(current, parent)
    }

    private fun classifyTailOrWrapperStep(current: PsiElement, parent: PsiElement?): StepResult = when {
        parent is KtBlockExpression ->
            boolStep(parent.statements.lastOrNull() === current && PsiValuePosition.isBlockValue(parent))
        parent is KtCatchClause ->
            boolStep(current is KtExpression && PsiValuePosition.isExpressionValue(current))
        isTransparentWrapper(parent) -> StepResult.CONTINUE
        else -> StepResult.NOT_CONSUMED
    }

    private fun isReceiverOf(current: PsiElement, parent: PsiElement?): Boolean =
        (parent is KtDotQualifiedExpression && parent.receiverExpression === current) ||
            (parent is KtSafeQualifiedExpression && parent.receiverExpression === current)

    private fun selectorOf(parent: PsiElement?): KtExpression? = when (parent) {
        is KtDotQualifiedExpression -> parent.selectorExpression
        is KtSafeQualifiedExpression -> parent.selectorExpression
        else -> null
    }

    private fun isWhenSubjectOrCondition(current: PsiElement, parent: PsiElement?): Boolean =
        (parent is KtWhenExpression && parent.subjectExpression === current) ||
            parent is KtWhenConditionWithExpression

    private fun isOwningWhenActive(parent: PsiElement?): Boolean {
        val whenExpr = when (parent) {
            is KtWhenExpression -> parent
            is KtWhenConditionWithExpression -> parent.parent?.parent as? KtWhenExpression
            else -> null
        }
        return whenExpr != null && isWhenActive(whenExpr)
    }

    private fun stepQualifiedReceiver(selector: KtExpression?): StepResult {
        val call = selector as? KtCallExpression
        return if (call != null && isSideEffectingCall(call)) StepResult.CONSUMED else StepResult.CONTINUE
    }

    private fun boolStep(flag: Boolean): StepResult =
        if (flag) StepResult.CONSUMED else StepResult.NOT_CONSUMED

    private fun isPropertyBindingConsumed(prop: KtProperty, body: KtExpression): Boolean {
        val local = prop.name
        return local != null && local != "_" && isConsumed(body, local, prop)
    }

    private fun isNoOpArgOwner(arg: KtValueArgument, expr: PsiElement): Boolean {
        val call = (arg.parent as? KtValueArgumentList)?.parent as? KtCallExpression
        val name = (expr as? KtNameReferenceExpression)?.getReferencedName()
        val owner: KtExpression? = call?.let { (it.parent as? KtDotQualifiedExpression) ?: it }
        return owner != null && name != null && NoSwallowedExceptions.isNoOpWrapperCall(owner, name)
    }

    private fun isSideEffectingCall(call: KtCallExpression): Boolean {
        val callee = call.calleeExpression?.text ?: return false
        return if (callee in SCOPE_CALLS) {
            isScopeLambdaConsuming(call)
        } else {
            callee !in PURE_INSPECTION_CALLS
        }
    }

    private fun isScopeLambdaConsuming(call: KtCallExpression): Boolean {
        val body = NoSwallowedExceptions.singleLambdaBody(call) ?: return false
        val literal = body.parent as? KtFunctionLiteral
        val param = literal?.valueParameters?.singleOrNull()?.name ?: "it"
        return body.statements.isNotEmpty() && isConsumed(body, param)
    }

    private fun isBranchingActive(expr: KtIfExpression): Boolean {
        if (PsiValuePosition.isExpressionValue(expr)) return true
        val thenActive = expr.then?.let(::hasActiveBody) == true
        val elseActive = expr.`else`?.let(::hasActiveBody) == true
        return thenActive || elseActive
    }

    private fun isWhenActive(expr: KtWhenExpression): Boolean {
        if (PsiValuePosition.isExpressionValue(expr)) return true
        return expr.entries.any { entry -> entry.expression?.let(::hasActiveBody) == true }
    }

    private fun hasActiveBody(expr: KtExpression): Boolean =
        expr !is KtBlockExpression || expr.statements.isNotEmpty()

    private val TRANSPARENT_WRAPPERS = listOf(
        KtParenthesizedExpression::class.java,
        KtBinaryExpression::class.java,
        KtBinaryExpressionWithTypeRHS::class.java,
        KtIsExpression::class.java,
        KtPrefixExpression::class.java,
        KtPostfixExpression::class.java,
        KtDoubleColonExpression::class.java,
        KtStringTemplateEntry::class.java,
        KtStringTemplateExpression::class.java,
        KtArrayAccessExpression::class.java,
    )

    private fun isTransparentWrapper(parent: PsiElement?): Boolean =
        TRANSPARENT_WRAPPERS.any { it.isInstance(parent) } ||
            (parent is KtContainerNode && parent.parent is KtArrayAccessExpression)
}

internal object DetektExceptionPosture {
    private val SECTION_HEADER = Regex("^([A-Za-z0-9_-]+):\\s*$")
    private val RULE_HEADER = Regex("^  ([A-Za-z0-9_-]+):\\s*$")
    private val REQUIRED_FORBIDDEN = listOf("SwallowedException", "EmptyCatchBlock")

    fun check(detektYaml: String): List<String> {
        val problems = mutableListOf<String>()
        val sections = parseSections(detektYaml)
        checkSwallowedException(sections["exceptions"], problems)
        checkEmptyCatchBlock(sections["empty-blocks"], problems)
        checkForbiddenSuppress(sections["style"], problems)
        return problems
    }

    private fun checkSwallowedException(section: Map<String, List<String>>?, problems: MutableList<String>) {
        if (section == null || !hasSetting(section["_section"].orEmpty(), "active", "true")) {
            problems += "detekt.yml exceptions section must be active: true"
        }
        val lines = section?.get("SwallowedException").orEmpty()
        if (!hasSetting(lines, "active", "true")) {
            problems += "detekt.yml exceptions.SwallowedException must be active: true"
        }
        if (!hasEmptyListSetting(lines, "ignoredExceptionTypes")) {
            problems += "detekt.yml exceptions.SwallowedException.ignoredExceptionTypes must be []"
        }
        if (!hasSetting(lines, "allowedExceptionNameRegex", "^$")) {
            problems += "detekt.yml exceptions.SwallowedException.allowedExceptionNameRegex must be '^$'"
        }
    }

    private fun checkEmptyCatchBlock(section: Map<String, List<String>>?, problems: MutableList<String>) {
        if (section == null || !hasSetting(section["_section"].orEmpty(), "active", "true")) {
            problems += "detekt.yml empty-blocks section must be active: true"
        }
        val lines = section?.get("EmptyCatchBlock").orEmpty()
        if (!hasSetting(lines, "active", "true")) {
            problems += "detekt.yml empty-blocks.EmptyCatchBlock must be active: true"
        }
        if (!hasSetting(lines, "allowedExceptionNameRegex", "^$")) {
            problems += "detekt.yml empty-blocks.EmptyCatchBlock.allowedExceptionNameRegex must be '^$'"
        }
    }

    private fun checkForbiddenSuppress(section: Map<String, List<String>>?, problems: MutableList<String>) {
        if (section == null || !hasSetting(section["_section"].orEmpty(), "active", "true")) {
            problems += "detekt.yml style section must be active: true"
        }
        val lines = section?.get("ForbiddenSuppress").orEmpty()
        if (!hasSetting(lines, "active", "true")) {
            problems += "detekt.yml style.ForbiddenSuppress must be active: true"
        }
        val listed = lines.map { it.trim() }
            .dropWhile { it != "rules:" }
            .drop(1)
            .takeWhile { it.startsWith("-") }
            .map { unquote(it.removePrefix("-").trim()) }
            .toSet()
        for (rule in REQUIRED_FORBIDDEN) {
            if (rule !in listed) {
                problems += "detekt.yml style.ForbiddenSuppress.rules must include '$rule'"
            }
        }
    }

    private fun parseSections(yaml: String): Map<String, Map<String, List<String>>> {
        val result = linkedMapOf<String, MutableMap<String, MutableList<String>>>()
        var currentSection: MutableMap<String, MutableList<String>>? = null
        var currentRule: String? = null
        for (rawLine in KotlinText.splitLines(yaml)) {
            val line = stripYamlComment(rawLine)
            if (line.isBlank()) continue
            val secMatch = SECTION_HEADER.matchEntire(line)
            val ruleMatch = RULE_HEADER.matchEntire(line)
            when {
                secMatch != null -> {
                    currentSection = result.getOrPut(secMatch.groupValues[1]) { linkedMapOf() }
                    currentRule = null
                }
                ruleMatch != null && currentSection != null -> {
                    currentRule = ruleMatch.groupValues[1]
                    val _ = currentSection.getOrPut(currentRule) { mutableListOf() }
                }
                currentSection != null -> {
                    currentSection.getOrPut(currentRule ?: "_section") { mutableListOf() } += line
                }
            }
        }
        return result
    }

    private fun hasSetting(lines: List<String>, key: String, expected: String): Boolean =
        lines.any { line ->
            val trimmed = line.trim()
            trimmed.startsWith("$key:") && unquote(trimmed.substringAfter("$key:").trim()) == expected
        }

    private fun hasEmptyListSetting(lines: List<String>, key: String): Boolean {
        val index = lines.indexOfFirst { it.trim().startsWith("$key:") }
        if (index < 0) return false
        val value = lines[index].trim().substringAfter("$key:").trim()
        val next = lines.getOrNull(index + 1)?.trim().orEmpty()
        return value == "[]" && !next.startsWith("-")
    }

    private fun stripYamlComment(line: String): String {
        var inSingle = false
        var inDouble = false
        for (i in line.indices) {
            val ch = line[i]
            val unquoted = !inSingle && !inDouble
            when {
                ch == '\'' && !inDouble -> inSingle = !inSingle
                ch == '"' && !inSingle -> inDouble = !inDouble
                ch == '#' && unquoted -> return line.substring(0, i).trimEnd()
            }
        }
        return line.trimEnd()
    }

    private fun unquote(value: String): String =
        value.removeSurrounding("'").removeSurrounding("\"")
}
