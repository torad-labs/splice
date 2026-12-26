// NEW: LAYOUT-01 — the one error body the launch, wrap and resume surfaces answer with, held once so
// the three slices refuse byte-identically (it is ControlPayloads.errorJson's shape).
package splice.launch

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.launch.recipe.LaunchChoices

internal object LaunchReplies {
    fun errorJson(message: String, choices: LaunchChoices? = null): String = buildJsonObject {
        put("error", message)
        choices?.let { selected ->
            putJsonObject("choices") {
                put("field", selected.field)
                putJsonArray("options") {
                    selected.options.forEach { option ->
                        add(
                            buildJsonObject {
                                put("value", option.value)
                                put("label", option.label)
                                put("edit", option.edit)
                            },
                        )
                    }
                }
            }
        }
    }.toString()
}
