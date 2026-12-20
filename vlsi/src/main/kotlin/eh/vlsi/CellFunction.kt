package eh.vlsi

import eh.kernel.*
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

/** A complete two-state specification. Its port order is always MSB first. */
@Serializable(with = CellFunctionSerializer::class)
sealed interface CellFunction {
    val name: String
    val inputs: List<String>
    val outputs: List<String>
    fun expected(index: Int): String

    fun interfacePorts() = inputs.associateWith { Port.IN } + outputs.associateWith { Port.OUT } +
        mapOf("VDD" to Port.PWR, "GND" to Port.GND)
    fun truth(): List<String> = (0 until (1 shl inputs.size)).map(::expected)

    /** Separate graph and memory scopes for different user-specified functions on the same pins. */
    val contractId: String get() = if (this is FunctionTable) "TABLE/${Canonical.hash(this)}" else name

    val supportsAlternatives: Boolean
        get() = this is FunctionTable || this == Gate.XOR2 || this == Gate.XNOR2 ||
            this == Gate.HALF_ADDER || this == Gate.FULL_ADDER
}

/** Preserve historical gate strings exactly, including their canonical hashes. */
object CellFunctionSerializer : KSerializer<CellFunction> {
    override val descriptor = JsonElement.serializer().descriptor

    override fun deserialize(decoder: Decoder): CellFunction {
        val format = decoder as JsonDecoder
        return when (val value = format.decodeJsonElement()) {
            is JsonObject -> format.json.decodeFromJsonElement(FunctionTable.serializer(),value)
            is JsonPrimitive -> Gate.entries.firstOrNull { value.isString && it.name == value.content }
                ?: fail(Code.INVALID_INPUT,"Unknown named function")
            else -> fail(Code.INVALID_INPUT,"Expected a function table or a named function")
        }
    }

    override fun serialize(encoder: Encoder, value: CellFunction) {
        val format = encoder as JsonEncoder
        format.encodeJsonElement(when (value) {
            is Gate -> JsonPrimitive(value.name)
            is FunctionTable -> format.json.encodeToJsonElement(FunctionTable.serializer(),value)
        })
    }
}

@Serializable
data class FunctionTable(
    override val inputs: List<String>,
    override val outputs: List<String>,
    val rows: List<String>,
    val schema: Int = SCHEMA
) : CellFunction {
    override val name get() = "TABLE"
    override fun truth() = rows
    override fun expected(index: Int) = rows.getOrNull(index) ?: fail(Code.INVALID_INPUT,"Input outside table")

    init {
        ensure(schema == SCHEMA && inputs.size in 1..4 && outputs.size in 1..3) {
            "Table profile requires 1..4 input ports and 1..3 output ports"
        }
        val names = inputs + outputs
        ensure(names.toSet().size == names.size && names.all { pin ->
            pin.matches(Regex("[A-Z][A-Z0-9_]{0,15}")) && pin !in setOf("VDD","GND") &&
                !pin.startsWith("EH_") && !pin.matches(Regex("U[0-9]+_.*"))
        }) { "Ports must be unique uppercase scalar identifiers outside the reserved rail and instance namespaces" }
        ensure(rows.size == 1 shl inputs.size && rows.all { row ->
            row.length == outputs.size && row.all { it == '0' || it == '1' }
        }) { "Specify every input word in ascending binary order with one bit per output" }
        ensure(outputs.indices.all { j -> rows.any { it[j] != rows.first()[j] } }, Code.UNSUPPORTED) {
            "Constant outputs require a tie-cell technology profile"
        }
        ensure(inputs.indices.all { bit -> rows.indices.any { i -> rows[i] != rows[i xor (1 shl bit)] } }) {
            "Every input must influence at least one output"
        }
    }
}
