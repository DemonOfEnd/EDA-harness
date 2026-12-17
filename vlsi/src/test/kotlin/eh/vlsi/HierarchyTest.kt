package eh.vlsi

import eh.kernel.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class HierarchyTest {
    @Test fun allSupportedArchitecturesPreserveTruthAndLocalNets() {
        for (gate in Gate.entries) {
            val options = if (gate in setOf(Gate.XOR2,Gate.XNOR2,Gate.HALF_ADDER,Gate.FULL_ADDER))
                Topology.entries.toList() else listOf(Topology.STATIC)
            for (topology in options) {
                val spec = Intent("top",gate,topology=topology,hierarchical=true)
                val tree = Hierarchy.from(spec)
                assertEquals(tree,Hierarchy.parse(tree.tsv()))
                val flat = tree.flatten()
                assertEquals(spec.build(),flat)
                val logic = Conduction.evaluate(flat,gate)
                assertTrue(logic.matches(gate),"$gate $topology $logic")
                assertTrue(Conduction.erc(flat,logic).isEmpty())
                val resized = spec.copy(nWidth=7,pWidth=8).build()
                assertEquals(resized,tree.withDimensions(resized).flatten())
            }
        }
    }

    @Test fun rejectUnboundPinsAliasesAndCycles() {
        val chain = Hierarchy.from(Intent("buf",Gate.BUFFER,hierarchical=true))
        val first = chain.uses.first()
        fun with(new: CellUse) = chain.copy(uses=listOf(new,chain.uses.last()))
        assertThrows(HarnessFailure::class.java) { with(first.copy(pins=first.pins-"A")) }
        assertThrows(HarnessFailure::class.java) { with(first.copy(pins=first.pins+("VDD" to "GND"))) }
        assertThrows(HarnessFailure::class.java) { with(first.copy(id="u1")) }
        assertThrows(HarnessFailure::class.java) { with(first.copy(prototype="missing")) }
        val blocks = Hierarchy.from(Intent("mux",Gate.MUX2,hierarchical=true))
        val last = blocks.uses.last()
        val cyclic = last.copy(pins=last.pins+("A" to "Y"))
        assertThrows(HarnessFailure::class.java) { blocks.copy(uses=blocks.uses.dropLast(1)+cyclic) }
        val flat = chain.flatten()
        assertEquals(Code.POLICY,assertThrows(HarnessFailure::class.java) {
            chain.withDimensions(flat.copy(devices=flat.devices.mapIndexed { i,m -> if (i==0) m.copy(width=7) else m }))
        }.code)
    }
}
