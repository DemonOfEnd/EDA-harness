package eh.vlsi

import eh.kernel.*

/** Only names created by this encoder ever become Verilog identifiers. */
object Verilog {
    private fun signals(circuit: Circuit, gate: Gate): Map<String, String> {
        val result = circuit.nets().withIndex().associate { it.value to "w${it.index}" }.toMutableMap()
        result["VDD"] = "vdd"
        result["GND"] = "gnd"
        gate.inputs.forEachIndexed { index, name -> result[name] = "i[${gate.inputs.lastIndex - index}]" }
        gate.outputs.forEachIndexed { index, name -> result[name] = "o[${gate.outputs.lastIndex - index}]" }
        return result
    }

    fun switches(circuit: Circuit, gate: Gate): String = buildString {
        val names = signals(circuit, gate)
        appendLine("module switches(input [${gate.inputs.lastIndex}:0] i, output [${gate.outputs.lastIndex}:0] o);")
        appendLine("  supply1 vdd; supply0 gnd;")
        (circuit.nets() - circuit.ports.keys).forEach { appendLine("  wire ${names.getValue(it)};") }
        circuit.devices.forEachIndexed { index, m ->
            val primitive = if (m.type == Polarity.P) "pmos" else "nmos"
            appendLine("  $primitive t$index (${names.getValue(m.drain)}, ${names.getValue(m.source)}, ${names.getValue(m.gate)});")
        }
        appendLine("endmodule")
    }

    /** Test stimulus contains no answers. The independent host oracle checks every emitted bit. */
    fun stimulus(gate: Gate): String = buildString {
        appendLine("module tb;")
        appendLine("  reg [${gate.inputs.lastIndex}:0] i; wire [${gate.outputs.lastIndex}:0] o;")
        appendLine("  switches dut (.i(i), .o(o));")
        appendLine("  initial begin")
        appendLine("    \$dumpfile(\"trace.vcd\"); \$dumpvars(0, tb);")
        gate.truth().indices.forEach { index ->
            appendLine("    i = ${gate.inputs.size}'d$index; #10; \$display(\"EH_ROW %b %b\",i,o);")
        }
        appendLine("    \$display(\"EH_DONE\"); \$finish;")
        appendLine("  end")
        appendLine("endmodule")
    }

    /** Logical pull-up equations are derived from actual pMOS paths, never from the golden rows. */
    fun extracted(circuit: Circuit, gate: Gate): String = buildString {
        val names = signals(circuit, gate)
        val pulls = circuit.devices.filter { it.type == Polarity.P }.groupBy { it.drain }
        val visited = mutableSetOf<String>()
        val visiting = mutableSetOf<String>()
        val assigns = mutableListOf<String>()
        fun derive(net: String): String {
            if (net == "VDD") return "1'b1"
            if (net == "GND") return "1'b0"
            val wire = names.getValue(net)
            if (net in gate.inputs || net in visited) return wire
            ensure(visiting.add(net), Code.UNSUPPORTED) { "Feedback is outside the combinational proof domain" }
            val drivers = pulls[net] ?: fail(Code.UNSUPPORTED, "No complementary pull-up for $net")
            val expression = drivers.joinToString(" | ") { "(~${derive(it.gate)} & ${derive(it.source)})" }
            assigns += "  assign $wire = $expression;"
            visiting -= net
            visited += net
            return wire
        }
        gate.outputs.forEach { derive(it) }
        appendLine("module actual(input [${gate.inputs.lastIndex}:0] i, output [${gate.outputs.lastIndex}:0] o);")
        visited.sorted().filterNot { it in circuit.ports }.forEach { appendLine("  wire ${names.getValue(it)};") }
        assigns.forEach(::appendLine)
        appendLine("endmodule")
    }

    fun golden(gate: Gate): String = buildString {
        appendLine("module expected(input [${gate.inputs.lastIndex}:0] i, output reg [${gate.outputs.lastIndex}:0] o);")
        appendLine("  always @* case(i)")
        gate.truth().forEachIndexed { i, row -> appendLine("    ${gate.inputs.size}'d$i: o = ${row.length}'b$row;") }
        appendLine("    default: o = 0;")
        appendLine("  endcase")
        appendLine("endmodule")
    }

    fun miter(gate: Gate, assertions: Boolean = false): String = buildString {
        appendLine("module miter(input [${gate.inputs.lastIndex}:0] i, output mismatch);")
        appendLine("  wire [${gate.outputs.lastIndex}:0] a, b;")
        appendLine("  actual left (.i(i), .o(a)); expected right (.i(i), .o(b));")
        appendLine("  assign mismatch = |(a ^ b);")
        if (assertions) appendLine("  always @* assert(!mismatch);")
        appendLine("endmodule")
    }
}
