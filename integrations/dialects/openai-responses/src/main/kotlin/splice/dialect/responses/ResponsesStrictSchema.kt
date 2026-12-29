// NEW: a caller's output schema rewritten into a vendor's strict subset, and the answer brought back to the caller's
// schema (2026-10-27). The subset is the vendor's fact (StrictSchemaSubset, stated in its provider module); this file
// only knows JSON Schema.
package splice.dialect.responses

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.wire.FIELD_TYPE
import splice.core.wire.JsonSchemaKeywords.ANY_OF
import splice.core.wire.JsonSchemaKeywords.ARRAY
import splice.core.wire.JsonSchemaKeywords.DEFINITIONS
import splice.core.wire.JsonSchemaKeywords.DEFS
import splice.core.wire.JsonSchemaKeywords.ENUM
import splice.core.wire.JsonSchemaKeywords.ITEMS
import splice.core.wire.JsonSchemaKeywords.OBJECT
import splice.core.wire.JsonSchemaKeywords.PROPERTIES
import splice.core.wire.JsonSchemaKeywords.REF

private const val REQUIRED = "required"
private const val ADDITIONAL = "additionalProperties"
private const val CONST = "const"
private const val NULL = "null"

internal object ResponsesStrictSchema {
    /** JSON Schema annotations: they describe a value without constraining it, so dropping one keeps its meaning. */
    private val ANNOTATIONS = setOf(
        "\$schema",
        "\$id",
        "\$comment",
        "default",
        "examples",
        "deprecated",
        "readOnly",
        "writeOnly",
    )

    /** Schema keys whose value is a list of schemas. */
    private val UNIONS = setOf(ANY_OF, "oneOf", "allOf")

    /** [schema] rewritten into [subset], and whether the rewrite made a field the caller left optional nullable. */
    data class Rewritten(val schema: JsonObject, val nullable: Boolean)

    /** [schema] rewritten into [subset]: objects closed and every key required where the subset asks, each optional
     *  field made nullable, annotations the subset does not take dropped. Null when no rewrite keeps every answer to
     *  it valid against [schema]: a keyword or format outside the subset, a reference it cannot follow, a free-form
     *  object, a size past its limits, or a null no reader could trace to the union branch it was answered for. */
    fun rewrite(schema: JsonObject, subset: StrictSchemaSubset): Rewritten? {
        val walk = Rewrite(schema, subset)
        val rewritten = walk.root() ?: return null
        return Rewritten(rewritten, walk.nullable).takeIf { walk.withinLimits() && walk.restorable() }
    }

    /** [value], an answer to a rewritten schema, brought back to [schema], the caller's: a field the caller left
     *  optional that the answer set to null is left out. */
    fun restore(value: JsonElement, schema: JsonObject): JsonElement = Restore(schema).of(value, listOf(schema))

    private fun types(schema: JsonObject): List<String> = when (val type = schema[FIELD_TYPE]) {
        is JsonPrimitive -> listOfNotNull(type.takeIf { it.isString }?.content)
        is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.content }
        is JsonObject, null -> emptyList()
    }

    private fun names(schema: JsonObject, key: String): List<String> =
        (schema[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    private fun ref(schema: JsonObject): String? = (schema[REF] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The schema a reference names inside [root]: `#`, `#/$defs/<name>` or `#/definitions/<name>`. */
    private fun target(root: JsonObject, ref: String): JsonObject? = when {
        ref == "#" -> root
        ref.startsWith("#/$DEFS/") -> (root[DEFS] as? JsonObject)?.get(ref.removePrefix("#/$DEFS/")) as? JsonObject
        ref.startsWith("#/$DEFINITIONS/") ->
            (root[DEFINITIONS] as? JsonObject)?.get(ref.removePrefix("#/$DEFINITIONS/")) as? JsonObject
        else -> null
    }

    /** An object schema, by its type or by the properties it describes. */
    private fun objectish(schema: JsonObject): Boolean = OBJECT in types(schema) || PROPERTIES in schema

    private fun nonEmpty(schema: JsonObject): Boolean =
        (listOf(ENUM) + UNIONS).all { key -> (schema[key] as? JsonArray)?.isNotEmpty() ?: (key !in schema) }

    /** Whether [schema] says null is valid: something in it names null, and no other constraint rules it out. */
    private fun acceptsNull(schema: JsonObject): Boolean {
        val constraints = schema.mapNotNull { (key, value) ->
            when (key) {
                FIELD_TYPE -> NULL in types(schema)
                ENUM -> (value as? JsonArray)?.contains(JsonNull) == true
                CONST -> value == JsonNull
                "allOf" -> branchesIn(value).all(::acceptsNull)
                in UNIONS -> branchesIn(value).any(::acceptsNull)
                REF -> false
                else -> null
            }
        }
        return constraints.isNotEmpty() && constraints.all { it }
    }

    private fun branchesIn(union: JsonElement): List<JsonObject> =
        (union as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    private fun reaches(edges: Map<String, List<String>>, start: String, target: String): Boolean {
        val seen = mutableSetOf<String>()
        val pending = ArrayDeque(edges[start].orEmpty())
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (next == target) return true
            if (seen.add(next)) pending.addAll(edges[next].orEmpty())
        }
        return false
    }

    /** Every reference in [schema], definitions aside. A worklist: the caller chooses how deep a schema nests. */
    private fun references(schema: JsonElement): List<String> = buildList {
        val pending = ArrayDeque<JsonElement>().apply { add(schema) }
        while (pending.isNotEmpty()) {
            when (val next = pending.removeFirst()) {
                is JsonObject -> {
                    ref(next)?.let(::add)
                    next.filterKeys { it != DEFS && it != DEFINITIONS }.values.forEach(pending::add)
                }
                is JsonArray -> pending.addAll(next)
                is JsonPrimitive -> Unit
            }
        }
    }

    /** Whether [schema] names no format, or one [formats] holds; null holds every format. */
    private fun formatHeld(schema: JsonObject, formats: Set<String>?): Boolean {
        val format = (schema["format"] as? JsonPrimitive)?.content
        return format == null || formats == null || format in formats
    }

    /** Whether [schema] makes no reference, or one that names a schema inside [root]. */
    private fun referenced(root: JsonObject, schema: JsonObject): Boolean =
        ref(schema)?.let { target(root, it) != null } ?: (REF !in schema)

    /** One walk of the caller's schema, counting what the subset limits. */
    private class Rewrite(private val root: JsonObject, private val subset: StrictSchemaSubset) {
        var nullable = false
            private set
        private var properties = 0
        private var enumValues = 0
        private var chars = 0
        private var ambiguous = false
        private val branches = Branches(root)

        fun root(): JsonObject? {
            val objectRoot = types(root) == listOf(OBJECT) && UNIONS.none { it in root }
            if (subset.objectRoot && !objectRoot) return null
            if (!subset.recursion && circular()) return null
            return node(root, level = 1)
        }

        fun withinLimits(): Boolean {
            val limits = subset.limits
            return listOf(properties to limits.properties, enumValues to limits.enumValues, chars to limits.stringChars)
                .all { (count, limit) -> limit == null || count <= limit }
        }

        /** Whether [Restore] can bring every answer back: a nullable field leaves none, or each answer tells which
         *  union branch it was given for. */
        fun restorable(): Boolean = !nullable || !ambiguous

        private fun node(source: JsonElement?, level: Int): JsonObject? {
            val schema = (source as? JsonObject)?.takeIf { admitted(it, level) } ?: return null
            count(schema)
            if (!branches.toldApart(schema)) ambiguous = true
            val inner = if (objectish(schema)) level + 1 else level
            val out = linkedMapOf<String, JsonElement>()
            for ((key, value) in schema) {
                if (key !in subset.keywords) continue
                out[key] = child(key, value, inner) ?: return null
            }
            return if (objectish(schema)) closed(schema, out) else JsonObject(out)
        }

        /** Whether every keyword, format and reference in [schema] lies inside the subset at [level]. */
        private fun admitted(schema: JsonObject, level: Int): Boolean {
            val keywords = schema.keys.all { it in subset.keywords || it in ANNOTATIONS }
            val levels = subset.limits.nestingLevels
            val nested = !objectish(schema) || levels == null || level <= levels
            return keywords && nested && formatHeld(schema, subset.formats) && referenced(root, schema) &&
                nonEmpty(schema)
        }

        private fun child(key: String, value: JsonElement, level: Int): JsonElement? = when (key) {
            PROPERTIES -> mapped(value as? JsonObject, level)
            ITEMS -> node(value, level)
            DEFS, DEFINITIONS -> mapped(value as? JsonObject, level = 1)
            ADDITIONAL -> value.takeIf { it is JsonPrimitive && !it.isString && it.booleanOrNull != null }
            in UNIONS -> listed(value as? JsonArray, level)
            else -> value
        }

        private fun mapped(schemas: JsonObject?, level: Int): JsonObject? {
            if (schemas == null) return null
            val out = linkedMapOf<String, JsonElement>()
            for ((name, schema) in schemas) {
                chars += name.length
                out[name] = node(schema, level) ?: return null
            }
            return JsonObject(out)
        }

        private fun listed(branches: JsonArray?, level: Int): JsonArray? {
            if (branches == null) return null
            val out = mutableListOf<JsonElement>()
            for (branch in branches) out += node(branch, level) ?: return null
            return JsonArray(out)
        }

        private fun count(schema: JsonObject) {
            val values = (schema[ENUM] as? JsonArray).orEmpty() + listOfNotNull(schema[CONST])
            enumValues += (schema[ENUM] as? JsonArray)?.size ?: 0
            chars += values.sumOf { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.length ?: 0 }
            properties += (schema[PROPERTIES] as? JsonObject)?.size ?: 0
        }

        /** An object schema closed and every key required, as the subset asks. A free-form object, or one that
         *  requires a key it does not describe, has no closed form an answer to it could take, and a subset without
         *  a keyword the closed form needs cannot hold it. */
        private fun closed(source: JsonObject, out: MutableMap<String, JsonElement>): JsonObject? {
            val props = out[PROPERTIES] as? JsonObject ?: return null
            val required = names(source, REQUIRED)
            if (props.isEmpty() || !props.keys.containsAll(required)) return null
            if (subset.closedObjects) out[ADDITIONAL] = JsonPrimitive(false)
            if (subset.everyKeyRequired) {
                val fields = props.mapValues { (name, schema) -> optional(name in required, schema) }
                if (!fields.values.all(::taken)) return null
                out[PROPERTIES] = JsonObject(fields)
                out[REQUIRED] = JsonArray(props.keys.map(::JsonPrimitive))
            }
            return JsonObject(out).takeIf(::taken)
        }

        private fun taken(schema: JsonElement): Boolean =
            schema is JsonObject && subset.keywords.containsAll(schema.keys)

        private fun optional(required: Boolean, schema: JsonElement): JsonElement {
            val node = schema as? JsonObject ?: return schema
            if (required || acceptsNull(node)) return node
            nullable = true
            val types = types(node)
            val scalar = types.isNotEmpty() && OBJECT !in types && ARRAY !in types && ENUM !in node && CONST !in node
            return if (scalar) {
                JsonObject(node + (FIELD_TYPE to JsonArray((types + NULL).map(::JsonPrimitive))))
            } else {
                JsonObject(
                    mapOf(ANY_OF to JsonArray(listOf(node, JsonObject(mapOf(FIELD_TYPE to JsonPrimitive(NULL)))))),
                )
            }
        }

        /** Whether a reference reaches, through further references, the schema it sits in. */
        private fun circular(): Boolean {
            val edges = mutableMapOf("#" to references(root))
            for (table in listOf(DEFS, DEFINITIONS)) {
                (root[table] as? JsonObject).orEmpty()
                    .forEach { (name, schema) -> edges["#/$table/$name"] = references(schema) }
            }
            return edges.keys.any { start -> reaches(edges, start, start) }
        }
    }

    /** The union branches a schema of [root] may stand for, and the one an answer was given for. */
    private class Branches(private val root: JsonObject) {
        /** The schemas an answer to one of [schemas] is held to: references followed, unions opened. */
        fun of(schemas: List<JsonObject>): List<JsonObject> {
            val seen = linkedSetOf<JsonObject>()
            val pending = ArrayDeque(schemas)
            while (pending.isNotEmpty()) {
                val next = pending.removeFirst()
                if (!seen.add(next)) continue
                val ref = ref(next)
                if (ref == null) {
                    UNIONS.forEach { key -> pending.addAll(next[key]?.let(::branchesIn).orEmpty()) }
                } else {
                    target(root, ref)?.let(pending::add)
                }
            }
            return seen.filter { ref(it) == null }
        }

        /** The object schema in [shapes] that [answer] was given for. Every key is required, so an answer holds
         *  exactly its branch's keys; branches of the same keys differ by a literal ([toldApart]). */
        fun answered(answer: JsonObject, shapes: List<JsonObject>): JsonObject? = shapes.firstOrNull { shape ->
            val properties = properties(shape)
            properties.keys == answer.keys && answer.all { (name, field) ->
                val omitted = field is JsonNull && name !in names(shape, REQUIRED)
                omitted || literals(properties[name])?.contains(field) ?: true
            }
        }

        /** Whether an answer to [schema] shows which of its union branches it was given for, wherever two branches
         *  would be brought back differently. */
        fun toldApart(schema: JsonObject): Boolean {
            if (UNIONS.none { it in schema }) return true
            val seen = mutableSetOf<List<JsonObject>>()
            var shapes = of(listOf(schema))
            while (shapes.size > 1 && seen.add(shapes)) {
                val sameKeys = shapes.filter { PROPERTIES in it }.groupBy { properties(it).keys }.values
                if (sameKeys.any { group -> !distinct(group) }) return false
                shapes = of(items(shapes))
            }
            return true
        }

        fun items(shapes: List<JsonObject>): List<JsonObject> = shapes.mapNotNull { asSchema(it[ITEMS]) }

        private fun distinct(group: List<JsonObject>): Boolean = group.withIndex().all { (index, one) ->
            group.drop(index + 1).all { other -> differByLiteral(one, other) || restoredAlike(one, other) }
        }

        /** Whether both branches require a property and fix it to literals they do not share. */
        private fun differByLiteral(one: JsonObject, other: JsonObject): Boolean =
            names(one, REQUIRED).intersect(names(other, REQUIRED).toSet()).any { name ->
                val here = literals(properties(one)[name])
                val there = literals(properties(other)[name])
                here != null && there != null && here.intersect(there).isEmpty()
            }

        /** Whether both branches leave out the same nulls, at every depth. */
        private fun restoredAlike(one: JsonObject, other: JsonObject): Boolean =
            names(one, REQUIRED).toSet() == names(other, REQUIRED).toSet() &&
                properties(one).all { (name, here) ->
                    val there = properties(other)[name]
                    here == there || listOf(here, there).none { nests(it) }
                }

        private fun nests(source: JsonElement?): Boolean =
            asSchema(source)?.keys.orEmpty().any { it in UNIONS || it == REF || it == PROPERTIES || it == ITEMS }

        /** The strings, booleans and null a schema fixes its value to, or null when it fixes none. A number is left
         *  out: one value has several spellings. */
        private fun literals(source: JsonElement?): Set<JsonElement>? {
            val shape = of(listOfNotNull(asSchema(source))).singleOrNull() ?: return null
            val values = shape[CONST]?.let { listOf(it) } ?: (shape[ENUM] as? JsonArray) ?: return null
            return values.toSet().takeIf { fixed -> fixed.all(::spelledOneWay) }
        }

        private fun spelledOneWay(value: JsonElement): Boolean =
            value is JsonPrimitive && (value is JsonNull || value.isString || value.booleanOrNull != null)

        private fun properties(shape: JsonObject): JsonObject = asSchema(shape[PROPERTIES]) ?: JsonObject(emptyMap())

        private fun asSchema(source: JsonElement?): JsonObject? = source as? JsonObject
    }

    /** An answer walked alongside the caller's schema, leaving out each null its optional fields came back as. */
    private class Restore(root: JsonObject) {
        private val branches = Branches(root)

        /** [value], an answer to one of [schemas]. */
        fun of(value: JsonElement, schemas: List<JsonObject>): JsonElement {
            val shapes = branches.of(schemas)
            return when (value) {
                is JsonObject -> branches.answered(value, shapes)?.let { objectOf(value, it) } ?: value
                is JsonArray -> branches.items(shapes).let { items -> JsonArray(value.map { of(it, items) }) }
                is JsonPrimitive -> value
            }
        }

        private fun objectOf(value: JsonObject, shape: JsonObject): JsonObject {
            val properties = shape[PROPERTIES] as? JsonObject
            val required = names(shape, REQUIRED).toSet()
            return JsonObject(
                value.filterNot { (name, field) -> field is JsonNull && name !in required }
                    .mapValues { (name, field) -> of(field, listOfNotNull(properties?.get(name) as? JsonObject)) },
            )
        }
    }
}
