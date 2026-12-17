package eh.harness

import eh.kernel.*
import kotlinx.serialization.json.*

inline fun <reified T> json(value: T): JsonElement = Canonical.codec.encodeToJsonElement(value)
fun JsonObject.string(name: String): String = this[name]?.jsonPrimitive?.content
    ?: fail(Code.INVALID_INPUT, "Missing $name")
fun JsonObject.opt(name: String): String? = get(name)?.jsonPrimitive?.content
fun JsonObject.int(name: String, default: Int): Int = get(name)?.jsonPrimitive?.int ?: default
fun JsonObject.mode() = opt("mode")?.let(Mode::valueOf) ?: Mode.STANDARD

data class Field(val schema: JsonObject, val validate: (JsonElement) -> Boolean)

fun textField(max: Int = 96, pattern: String? = null, options: List<String> = emptyList()): Field {
    val regex = pattern?.let(::Regex)
    return Field(buildJsonObject {
        put("type", "string")
        put("minLength", 1)
        put("maxLength", max)
        if (pattern != null) put("pattern", pattern)
        if (options.isNotEmpty()) put("enum", json(options))
    }) {
        it is JsonPrimitive && it.isString && it.content.length in 1..max && (regex == null || regex.matches(it.content)) &&
            (options.isEmpty() || it.content in options)
    }
}

fun numberField(min: Int, max: Int) = Field(buildJsonObject {
    put("type", "integer")
    put("minimum", min)
    put("maximum", max)
}) { it is JsonPrimitive && !it.isString && it.intOrNull?.let { n -> n in min..max } == true }

fun boolField() = Field(buildJsonObject { put("type", "boolean") }) {
    it is JsonPrimitive && !it.isString && it.booleanOrNull != null
}

fun listField(item: Field, min: Int, max: Int) = Field(buildJsonObject {
    put("type", "array")
    put("items", item.schema)
    put("minItems", min)
    put("maxItems", max)
}) { it is JsonArray && it.size in min..max && it.all(item.validate) }

fun objectField(fields: Map<String, Field>, required: Set<String>) = Field(buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(fields.mapValues { it.value.schema }))
    put("required", json(required.sorted()))
    put("additionalProperties", false)
}) { value ->
    value is JsonObject && value.keys.containsAll(required) && value.all { (key, v) -> fields[key]?.validate?.invoke(v) == true }
}

inline fun <reified T : Enum<T>> enumField() = textField(options = enumValues<T>().map { it.name })
val identifier = textField(96, "^[a-zA-Z][a-zA-Z0-9_.-]{0,95}$")
val digest = textField(64, "^[0-9a-f]{64}$")
val entityId = textField(255, "^[a-zA-Z0-9_][a-zA-Z0-9_.:/@-]{0,254}$")

class Tool(
    val name: String, val description: String, required: List<String>, fields: Map<String, Field>,
    val write: Boolean = false, val projectScoped: Boolean = true,
    private val action: (JsonObject) -> JsonElement
) {
    val fieldMap = if (projectScoped) mapOf("project" to identifier) + fields else fields
    val requiredKeys = (if (projectScoped) listOf("project") + required else required).toSet()
    val input = objectField(fieldMap, requiredKeys)
    init { require(fieldMap.keys.containsAll(requiredKeys)) }
    fun call(args: JsonObject, readOnly: Boolean): JsonElement {
        ensure(!readOnly || !write, Code.POLICY) { "Read-only session" }
        ensure(input.validate(args)) {
            val invalid = args.keys.filter { fieldMap[it]?.validate?.invoke(args.getValue(it)) != true }
            val missing = requiredKeys - args.keys
            "Invalid arguments for $name. Missing ${missing.sorted()}, unexpected or invalid ${invalid.take(12).map { it.take(50) }}"
        }
        return action(args)
    }
}
