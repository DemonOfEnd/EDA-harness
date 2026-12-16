package eh.kernel

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.InputStream
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.HexFormat

/** EH-JSON/1. Keys are sorted by UTF-16 code unit. Numbers are exact finite decimals. */
object Canonical {
    val codec = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        allowSpecialFloatingPointValues = false
        explicitNulls = false
    }

    private fun quote(value: String): String {
        ensure(value.toByteArray().toString(Charsets.UTF_8) == value) { "Invalid UTF-16 string" }
        return codec.encodeToString(value)
    }

    fun render(value: JsonElement, depth: Int = 0): String {
        ensure(depth <= 64) { "JSON nesting exceeds 64" }
        return when (value) {
            is JsonObject -> value.entries.sortedBy { it.key }.joinToString(",", "{", "}") {
                quote(it.key) + ":" + render(it.value, depth + 1)
            }
            is JsonArray -> value.joinToString(",", "[", "]") { render(it, depth + 1) }
            JsonNull -> "null"
            is JsonPrimitive -> when {
                value.isString -> quote(value.content)
                value.booleanOrNull != null -> value.content
                else -> {
                    ensure(value.content.length <= 256) { "Numeric literal too long" }
                    val n = try { BigDecimal(value.content) }
                    catch (_: NumberFormatException) { fail(Code.INVALID_INPUT, "Invalid number") }
                    ensure(n.scale() in -1024..1024) { "Decimal exponent outside EH-JSON/1" }
                    n.stripTrailingZeros().toPlainString()
                }
            }
        }
    }

    inline fun <reified T> text(value: T): String = render(codec.encodeToJsonElement(value))
    inline fun <reified T> hash(value: T): String = sha256(text(value))
    inline fun <reified T> parse(text: String): T =
        try { codec.decodeFromString<T>(text) }
        catch (e: IllegalArgumentException) { fail(Code.INVALID_INPUT, "Invalid ${T::class.simpleName} payload") }
}

fun ByteArray.hex(): String = HexFormat.of().formatHex(this)
fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
fun sha256(text: String): String = sha256(text.toByteArray())
fun sha256(input: InputStream): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        md.update(buf, 0, n)
    }
    return md.digest().hex()
}

private val HASH = Regex("[0-9a-f]{64}")
private val KEY = Regex("[a-zA-Z][a-zA-Z0-9_.-]{0,95}")
private val ENTITY = Regex("[a-zA-Z0-9_][a-zA-Z0-9_.:/@-]{0,254}")
fun validHash(value: String) = value.also { ensure(HASH.matches(it)) { "Expected a lowercase SHA-256" } }
fun key(value: String) = value.also { ensure(KEY.matches(it)) { "Invalid identifier" } }
fun entity(value: String) = value.also {
    ensure(ENTITY.matches(it) && ".." !in it && "//" !in it) { "Invalid entity identifier" }
}

@Serializable
enum class Code {
    INVALID_INPUT, NOT_FOUND, CONFLICT, POLICY, RESOURCE_LIMIT, INTEGRITY,
    ENGINE_ERROR, VERIFICATION_FAILED, TIMEOUT, CANCELLED, UNSUPPORTED, BUSY, INTERNAL
}

class HarnessFailure(val code: Code, override val message: String, val details: JsonObject? = null) :
    RuntimeException(message)

fun fail(code: Code, reason: String, details: JsonObject? = null): Nothing = throw HarnessFailure(code, reason, details)
inline fun ensure(ok: Boolean, code: Code = Code.INVALID_INPUT, message: () -> String) {
    if (!ok) fail(code, message())
}

@Serializable
enum class Severity { INFO, WARNING, ERROR, CRITICAL }

@Serializable
data class Diagnostic(
    val code: String, val message: String, val severity: Severity, val subject: String? = null
) {
    init {
        key(code)
        ensure(message.isNotBlank() && message.length <= 4096) { "Invalid diagnostic" }
        subject?.let(::entity)
    }
}
