package eh.vlsi

import eh.kernel.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.random.Random

class TableSynthesisTest {
    private fun exercise(table: FunctionTable, hierarchy: Boolean) {
        for (basis in Topology.entries) {
            val mapping = TableSynthesis.map(table,basis)
            assertTrue(mapping.matches(table))
            assertEquals(mapping,Canonical.parse<Mapping>(Canonical.text(mapping)))
            val spec = Intent("comb",table,topology=basis,hierarchical=hierarchy)
            assertEquals(spec,Canonical.parse<Intent>(Canonical.text(spec)))
            val circuit = spec.build()
            assertEquals(mapping.transistorCount,circuit.devices.size)
            val actual = Conduction.evaluate(Circuit.parse(circuit.tsv()),table)
            assertTrue(actual.matches(table), "$basis $table $actual")
            assertEquals(emptyList<String>(),Conduction.erc(circuit,actual))
            assertTrue(mapping.depth in 1..mapping.steps.size)
        }
    }

    @Test fun allEssentialFunctionsOfUpToThreeInputs() {
        for (size in 1..3) {
            val pins = List(size) { "X$it" }
            var count = 0
            for (mask in 0 until (1 shl (1 shl size))) {
                val rows = List(1 shl size) { ((mask shr it) and 1).toString() }
                if ((0 until size).any { bit -> rows.indices.all { i -> rows[i] == rows[i xor (1 shl bit)] } }) continue
                exercise(FunctionTable(pins,listOf("Z"),rows),false)
                count++
            }
            assertEquals(listOf(2,10,218)[size-1],count)
        }
    }

    @Test fun fourInputsAndSharedNetworks() {
        val rng = Random(231004)
        repeat(24) { trial ->
            val outputs = List(2+trial%2) { "Z$it" }
            val table = FunctionTable(listOf("T0","B","A","T1"),outputs,
                List(16) { rng.nextInt(1 shl outputs.size).toString(2).padStart(outputs.size,'0') })
            exercise(table,trial%3 != 0)
        }
        // A direct input, its complement and another copy must all have their own driven wires.
        for (hierarchy in listOf(false,true)) {
            exercise(FunctionTable(listOf("T0"),listOf("Y","T1","Y2"),listOf("010","101")),hierarchy)
            exercise(FunctionTable(listOf("I","J"),listOf("A","B","C"),listOf("001","110","110","001")),hierarchy)
        }
    }

    @Test fun validationAndLegacyEncoding() {
        val legacy = """{"gate":"INV","hierarchical":false,"length":2,"nWidth":3,"name":"inv","pWidth":6,"schema":1,"topology":"STATIC"}"""
        assertEquals(legacy,Canonical.text(Intent("inv",Gate.INV)))
        assertEquals(Gate.INV,Canonical.parse<Intent>(legacy).gate)
        assertEquals(Gate.INV,Canonical.parse<CellFunction>("\"INV\""))
        val inv = FunctionTable(listOf("I"),listOf("Q"),listOf("1","0"))
        assertEquals(inv,Canonical.parse<CellFunction>(Canonical.text<CellFunction>(inv)))
        assertEquals("TABLE/${Canonical.hash(inv)}",inv.contractId)
        assertNotEquals(inv.contractId,inv.copy(rows=listOf("0","1")).contractId)
        assertEquals("INV",Gate.INV.contractId)
        for (bad in listOf("Q","VDD","GND","EH_W0","U13_T0","a","A.0","1X","I\n","X".repeat(17))) {
            assertThrows(HarnessFailure::class.java) { inv.copy(inputs=listOf(bad)) }
        }
        for (bad in listOf(listOf("00","1"),listOf("1"),listOf("0","x"),listOf("1","0","0"))) {
            assertThrows(HarnessFailure::class.java) { inv.copy(rows=bad) }
        }
        assertThrows(HarnessFailure::class.java) { inv.copy(inputs=listOf("A","B"),rows=listOf("1","1","0","0")) }
        assertThrows(HarnessFailure::class.java) { inv.copy(schema=2) }
        assertEquals(Code.UNSUPPORTED,assertThrows(HarnessFailure::class.java) { inv.copy(rows=listOf("0","0")) }.code)
        val mapped = TableSynthesis.map(inv,Topology.STATIC)
        assertFalse(mapped.matches(inv.copy(rows=listOf("0","1"))))
        assertThrows(HarnessFailure::class.java) { mapped.copy(steps=mapped.steps+mapped.steps) }
        assertThrows(HarnessFailure::class.java) { mapped.copy(steps=listOf(mapped.steps.single().copy(a="Q"))) }
    }
}
