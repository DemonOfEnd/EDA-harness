package eh.vlsi

import eh.kernel.*

/** Only names created by this encoder ever become Verilog identifiers. */
object Verilog {
    private fun signals(circuit: Circuit, gate: CellFunction): Map<String, String> {
        val result = circuit.nets().withIndex().associate { it.value to "w${it.index}" }.toMutableMap()
        result["VDD"] = "vdd"
        result["GND"] = "gnd"
        gate.inputs.forEachIndexed { index, name -> result[name] = "i[${gate.inputs.lastIndex - index}]" }
        gate.outputs.forEachIndexed { index, name -> result[name] = "o[${gate.outputs.lastIndex - index}]" }
        return result
    }

    fun switches(circuit: Circuit, gate: CellFunction): String = buildString {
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
    fun stimulus(gate: CellFunction): String = buildString {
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

    const val MODEL = "static-cmos-rails-v2"

    /** Directed static CMOS. A gate or output must have exactly one path polarity conducting.
     * Intermediate nodes of series stacks can float when the stack is off. */
    fun extracted(circuit: Circuit, gate: CellFunction): String = buildString {
        ensure(circuit.ports == gate.interfacePorts()) { "Native exports do not implement the specified interface" }
        val high = signals(circuit, gate)
        val low = circuit.nets().withIndex().associate { it.value to "l${it.index}" }
        val drivers = circuit.devices.groupBy { it.drain to it.type }
        val visited = mutableSetOf<Pair<String, Polarity>>()
        val visiting = mutableSetOf<Pair<String, Polarity>>()
        val wires = sortedSetOf<String>()
        val assigns = mutableListOf<String>()

        fun derive(net: String, rail: Polarity): String {
            val pullUp = rail == Polarity.P
            if (net == "VDD" || net == "GND") return if ((net == "VDD") == pullUp) "1'b1" else "1'b0"
            if (net in gate.inputs) {
                val input = high.getValue(net)
                return if (pullUp) input else "(~$input)"
            }
            val key = net to rail
            val wire = (if (pullUp) high else low).getValue(net)
            if (key in visited) return wire
            ensure(visiting.add(key), Code.UNSUPPORTED) { "Feedback is outside the combinational proof domain" }
            val expression = drivers[key].orEmpty().joinToString(" | ") { m ->
                val control = derive(m.gate, Polarity.P)
                val enabled = if (pullUp) "~$control" else control
                "($enabled & ${derive(m.source, rail)})"
            }.ifEmpty { "1'b0" }
            if (!pullUp || net !in gate.outputs) wires += wire
            assigns += "  assign $wire = $expression;"
            visiting -= key
            visited += key
            return wire
        }

        val observed = (gate.outputs + circuit.devices.map { it.gate }).toSortedSet() -
            gate.inputs.toSet() - setOf("GND", "VDD")
        val fault = observed.joinToString(" | ") { net ->
            "(${derive(net, Polarity.P)} == ${derive(net, Polarity.N)})"
        }
        appendLine("module actual(input [${gate.inputs.lastIndex}:0] i, output [${gate.outputs.lastIndex}:0] o, output drive_fault);")
        wires.forEach { appendLine("  wire $it;") }
        assigns.forEach(::appendLine)
        appendLine("  assign drive_fault = $fault;")
        appendLine("endmodule")
    }

    fun golden(gate: CellFunction): String = RtlIR.from(gate).verilog()

    fun miter(gate: CellFunction, assertions: Boolean = false): String = buildString {
        appendLine("module miter(input [${gate.inputs.lastIndex}:0] i, output drive_fault, logic_fault, mismatch);")
        appendLine("  wire [${gate.outputs.lastIndex}:0] a, b;")
        appendLine("  actual left (.i(i), .o(a), .drive_fault(drive_fault)); expected right (.i(i), .o(b));")
        appendLine("  assign logic_fault = |(a ^ b);")
        appendLine("  assign mismatch = drive_fault | logic_fault;")
        if (assertions) appendLine("  always @* assert(!mismatch);")
        appendLine("endmodule")
    }
}
