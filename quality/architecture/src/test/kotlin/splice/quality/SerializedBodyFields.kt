package splice.quality

import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtStringTemplateExpression

/** Explicit wire keys on properties, separate from the settings a config constructor accepts. */
internal object SerializedBodyFields {
    data class Field(val key: String, val property: String, val type: String)

    /** The @SerialName properties in the body of the class whose primary constructor is [constructor], whatever stands
     *  between the two: a supertype list, a comment, or nothing. A class with no body has none. */
    fun after(source: String, constructor: KotlinText.Span): List<Field> {
        val closer = KotlinPsi.psi.createFile(source).findElementAt(constructor.closerAt)
        val properties = PsiTreeUtil.getParentOfType(closer, KtClass::class.java)?.body?.properties.orEmpty()
        return properties.mapNotNull { property ->
            serialName(property)?.let { Field(it, property.name.orEmpty(), property.typeReference?.text.orEmpty()) }
        }
    }

    private fun serialName(property: KtProperty): String? {
        val annotation = property.annotationEntries.firstOrNull { it.shortName?.asString() == "SerialName" }
        val key = annotation?.valueArguments?.single()?.getArgumentExpression() as? KtStringTemplateExpression
        return key?.entries?.joinToString("") { it.text }
    }
}
