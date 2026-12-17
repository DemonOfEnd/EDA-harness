package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class VlsiTest {
    @TempDir lateinit var root: Path

    @Test fun gateLibrary() {
        for (gate in Gate.entries) {
            val topologies = if (gate in listOf(Gate.XOR2, Gate.XNOR2, Gate.HALF_ADDER, Gate.FULL_ADDER))
                Topology.entries.toList() else listOf(Topology.STATIC)
            for (topology in topologies) {
                val circuit = Intent("test", gate, topology = topology).build()
                val table = Conduction.evaluate(circuit, gate)
                assertEquals(circuit, Circuit.parse(circuit.tsv()))
                assertTrue(Conduction.erc(circuit, table).isEmpty(), "$gate $topology $table")
                assertTrue(table.matches(gate), "$gate $topology $table")
                assertTrue("assign o" in Verilog.extracted(circuit, gate))
            }
        }
        assertNull(Digital.checkRows(Gate.INV, listOf("EH_ROW 0 1")))
        assertNull(Digital.checkRows(Gate.INV, listOf("EH_ROW 0 1","EH_ROW 0 0")))
        assertEquals(1, Digital.checkRows(Gate.INV, listOf("EH_ROW 0 x","EH_ROW 1 0"))!!.size)
        assertThrows(HarnessFailure::class.java) { Intent("module; bad", Gate.INV) }
    }

    private fun withEngines(block: (Repository, VlsiDomain) -> Unit) {
        val project = Path.of(System.getProperty("harness.root"))
        val jar = project.resolve("vendor/electric/electric-9.08.1.jar")
        Repository(root, 128L * MIB, VlsiPolicies).use { repo ->
            val limits = Limits(1, 768, 128, 8)
            ProcessRunner(Governor(root, limits), Tools(listOf(project.resolve(".work/bin")))).use { runner ->
                val vlsi = VlsiDomain(repo, runner, jar, Cancellation(300))
                repo.open("demo")
                block(repo, vlsi)
            }
        }
    }

    @Test fun realElectricIcarusYosys() = withEngines { repo, vlsi ->
        var previous: String? = null
        for (gate in Gate.entries) {
            val spec = Intent("demo", gate)
            val candidate = vlsi.create("demo", previous, spec)
            val evidence = vlsi.verify(candidate, VlsiPolicies.forDomain("vlsi", Mode.STANDARD))
            assertTrue(evidence.accepted(), evidence.checks.filter { it.status != Outcome.PASS }.joinToString("\n") { check ->
                check.toString() + "\n" + check.artifacts.filter { it.name.endsWith(".log") }.joinToString("\n") {
                    repo.cas.text(it.blob).takeLast(1000)
                }
            })
            assertEquals(spec.build(), vlsi.circuit(candidate))
            val rtl = repo.cas.decode<RtlIR>(candidate.artifact("rtl.json").blob)
            assertEquals(RtlIR.from(gate),rtl)
            val reference = candidate.artifact("reference.v").blob
            assertEquals(rtl.verilog(),repo.cas.text(reference))
            val proof = evidence.checks.single { it.name == "equivalence" }
            assertEquals(reference,proof.artifacts.single { it.name == "reference.v" }.blob)
            assertTrue(repo.cas.text(proof.artifacts.single { it.name == "proof.v" }.blob).contains(rtl.verilog()))
            val pub = repo.mutate("demo", previous, "make$gate", Canonical.hash(spec), Mode.STANDARD,
                Verifier { _, _ -> evidence }) { candidate }
            assertTrue(repo.evidence("demo", pub.proof).accepted())
            previous = pub.revision
        }
        assertEquals(Gate.entries.size.toLong(), repo.integrity().revisions)
    }

    @Test fun falseIntentFailsClosed() = withEngines { repo, vlsi ->
        val nand = Intent("wrong", Gate.NAND2).build()
        val claim = Intent("wrong", Gate.NOR2)
        val ex = assertThrows(HarnessFailure::class.java) {
            repo.mutate("demo", null, "bad", sha256("wrong"), Mode.STANDARD, vlsi) {
                vlsi.create("demo", null, claim, nand)
            }
        }
        assertEquals(Code.VERIFICATION_FAILED, ex.code, ex.message)
        assertNull(repo.head("demo").revision)
        val ev = repo.evidence("demo", ex.details!!["proof"]!!.jsonPrimitive.content)
        for (name in listOf("simulation", "truth", "equivalence")) {
            assertEquals(Outcome.FAIL, ev.checks.single { it.name == name }.status, ev.checks.toString())
        }
    }
}
