package splice.provider.openai.output

import splice.dialect.responses.StrictSchemaLimits
import splice.dialect.responses.StrictSchemaSubset

/** Supported schemas in https://developers.openai.com/api/docs/guides/structured-outputs. */
public object OpenAiStrictOutput {
    /** Both the public API and the ChatGPT backend require this subset even outside the daemon. */
    public fun subset(): StrictSchemaSubset =
        StrictSchemaSubset(
            closedObjects = true,
            everyKeyRequired = true,
            keywords = setOf(
                "type",
                "properties",
                "required",
                "additionalProperties",
                "items",
                "enum",
                "const",
                "anyOf",
                "\$ref",
                "\$defs",
                "definitions",
                "description",
                "title",
                "pattern",
                "format",
                "multipleOf",
                "maximum",
                "exclusiveMaximum",
                "minimum",
                "exclusiveMinimum",
                "minItems",
                "maxItems",
            ),
            formats = setOf("date-time", "time", "date", "duration", "email", "hostname", "ipv4", "ipv6", "uuid"),
            recursion = true,
            objectRoot = true,
            limits = StrictSchemaLimits(
                nestingLevels = 10,
                properties = 5000,
                enumValues = 1000,
                stringChars = 120_000,
            ),
        )
}
