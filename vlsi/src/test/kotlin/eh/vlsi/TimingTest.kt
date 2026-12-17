package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class TimingTest {
    @TempDir lateinit var root: Path

    @Test fun eulerTourContainsEveryDirectedEdgeOnce() {
        for (n in 1..8) {
            val vectors = Timing.vectors(n)
            assertEquals(0,vectors.first())
            assertEquals(0,vectors.last())
            val edges = vectors.zipWithNext()
            assertEquals(n * (1 shl n),edges.size)
            assertEquals(edges.size,edges.toSet().size)
            assertTrue(edges.all { (a,b) -> Integer.bitCount(a xor b) == 1 })
        }
    }

    @Test fun staticTimingFromExtractedTransitions() {
        val project = Path.of(System.getProperty("harness.root"))
        Repository(root,256L*MIB,VlsiPolicies).use { repo ->
            val limits = Limits(1,768,256,8)
            ProcessRunner(Governor(root,limits), Tools(listOf(project.resolve(".work/bin")))).use { runner ->
                val timing = Timing(repo,runner,Cancellation(240))
                for (gate in listOf(Gate.INV,Gate.NAND2,Gate.MUX2,Gate.FULL_ADDER)) {
                    val check = timing.verify(Intent("test",gate).build(),gate)
                    assertEquals(Outcome.PASS,check.status, "$gate ${check.observation}\n" +
                        check.artifacts.filter { it.name.endsWith(".log") }.joinToString("\n") { repo.cas.text(it.blob).takeLast(850) })
                    assertEquals(800.0,check.measurements.getValue("slack").value + check.measurements.getValue("maxDelay").value,.01)
                    val records = repo.cas.decode<List<Transition>>(check.artifacts.single { it.name == "transitions.json" }.blob)
                    assertEquals(3,records.map { it.corner }.distinct().size)
                    assertEquals(gate.inputs.toSet(),records.map { it.input }.toSet())
                    assertEquals(gate.outputs.toSet(),records.map { it.output }.toSet())
                }
                val wrong = timing.verify(Intent("test",Gate.NAND2).build(),Gate.NOR2)
                assertEquals(Outcome.FAIL,wrong.status)
            }
        }
    }
}
