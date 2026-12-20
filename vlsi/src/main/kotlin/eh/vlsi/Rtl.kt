package eh.vlsi

import eh.kernel.*
import kotlinx.serialization.Serializable

@Serializable
data class CaseBranch(val input: Int, val bits: String)

/**
 * The finite combinational subset is total over binary input words. The port lists
 * map logical names to the input/output buses, most significant bit first.
 * This model is an executable specification, not an import of the switch netlist.
 */
@Serializable
data class RtlIR(
    val inputs: List<String>, val outputs: List<String>, val branches: List<CaseBranch>,
    val module: String = "expected", val encoding: String = "msb-first-case-v1", val schema: Int = SCHEMA
) {
    init {
        ensure(schema == SCHEMA && module == "expected" && encoding == "msb-first-case-v1" &&
            inputs.size in 1..12 && outputs.size in 1..32) { "Invalid RTL profile" }
        val names = inputs + outputs
        names.forEach(::signal)
        ensure(names.map { it.uppercase() }.distinct().size == names.size &&
            names.none { it.uppercase() in setOf("GND","VDD") }) { "Ambiguous RTL port mapping" }
        ensure(branches.size == (1 shl inputs.size) && branches.withIndex().all { (i,branch) ->
            branch.input == i && branch.bits.length == outputs.size && branch.bits.all { it == '0' || it == '1' }
        }) { "Every valid binary input requires one ordered assignment of the declared output width" }
    }

    fun evaluate(input: Map<String,Boolean>): Map<String,Boolean> {
        ensure(input.keys == inputs.toSet()) { "Unbound RTL port" }
        val index = inputs.fold(0) { word,name -> 2*word + if (input.getValue(name)) 1 else 0 }
        return outputs.mapIndexed { i,name -> name to (branches[index].bits[i] == '1') }.toMap()
    }

    fun verilog(checkDrives: Boolean = false): String = buildString {
        // Only fixed identifiers and validated word literals become Verilog tokens.
        val drive = if (checkDrives) ", output drive_fault" else ""
        appendLine("module expected(input [${inputs.lastIndex}:0] i, output reg [${outputs.lastIndex}:0] o$drive);")
        if (checkDrives) appendLine("  assign drive_fault = 1'b0;")
        appendLine("  always @* case(i)")
        for ((word,result) in branches) appendLine("    ${inputs.size}'d$word: o = ${outputs.size}'b$result;")
        appendLine("    default: o = ${outputs.size}'bx;")
        appendLine("  endcase")
        appendLine("endmodule")
    }

    companion object {
        fun from(gate: CellFunction) = RtlIR(gate.inputs,gate.outputs,gate.truth().mapIndexed(::CaseBranch))
    }
}
