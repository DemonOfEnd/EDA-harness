package eh.vlsi

import eh.kernel.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RtlTest {
    @Test fun executableIrPreservesNamedBitOrder() {
        for (gate in Gate.entries) {
            val rtl = RtlIR.from(gate)
            assertEquals(rtl,Canonical.parse<RtlIR>(Canonical.text(rtl)))
            assertEquals(rtl.verilog(),Verilog.golden(gate))
            val cmos = Intent("cell",gate).build()
            val actual = Conduction.evaluate(cmos,gate)
            for (row in actual.rows) {
                val input = rtl.inputs.mapIndexed { i,name -> name to (row.input[i] == '1') }.reversed().toMap()
                val output = rtl.evaluate(input)
                assertEquals(row.output,rtl.outputs.joinToString("") { if (output.getValue(it)) "1" else "0" })
            }
        }
        val rtl = RtlIR.from(Gate.FULL_ADDER)
        assertEquals(mapOf("SUM" to false,"COUT" to true),
            rtl.evaluate(mapOf("A" to true,"B" to false,"CIN" to true)))
    }

    @Test fun rejectsIncompleteMappingsInconsistentDimensionsAndUnits() {
        val rtl = RtlIR.from(Gate.MUX2)
        assertThrows(HarnessFailure::class.java) { rtl.copy(outputs=listOf("a")) }
        assertThrows(HarnessFailure::class.java) { rtl.copy(branches=rtl.branches.drop(1)) }
        assertThrows(HarnessFailure::class.java) { rtl.copy(branches=rtl.branches.reversed()) }
        assertThrows(HarnessFailure::class.java) { rtl.copy(branches=rtl.branches.dropLast(1)+CaseBranch(7,"x")) }
        assertThrows(HarnessFailure::class.java) { rtl.copy(module="module other") }
        assertThrows(HarnessFailure::class.java) { rtl.evaluate(mapOf("A" to true)) }
        assertThrows(HarnessFailure::class.java) { TechnologyIR(load=Quantity(10.0,"ps")) }
        assertThrows(HarnessFailure::class.java) { ConstraintsIR(listOf("Y"),emptyList()) }
        assertThrows(HarnessFailure::class.java) { ConstraintsIR(listOf("Y"),listOf("0","1","1")) }
        assertThrows(HarnessFailure::class.java) {
            ArchitectureIR("unit",Gate.NAND2,Gate.NAND2.interfacePorts(),"STATIC",Gate.NOR2.truth())
        }
        val observed = Conduction.evaluate(Intent("unit",Gate.MUX2).build(),Gate.MUX2)
        assertThrows(HarnessFailure::class.java) { observed.copy(rows=observed.rows.reversed()) }
    }
}
