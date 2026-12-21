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
            ProcessRunner(Governor(root,limits), testTools(project)).use { runner ->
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
                    val log = repo.cas.text(check.artifacts.single { it.name == "timing.log" }.blob)
                    assertEquals(check.measurements.getValue("slack").value, CellTimingReport.slack(log,records)!! * 1000)
                    val first = records.first()
                    val variants = listOf(
                        "0.100000    0.100000" to "0.110000    0.100000",
                        "Startpoint: ${first.input} " to "Startpoint: other ",
                        "Endpoint: ${first.output} " to "Endpoint: other ",
                        "cell0/${first.output} " to "cell0/other ",
                        "0.900000   data required time" to "0.920000   data required time",
                        "clock reconvergence pessimism" to "clock uncertainty",
                        "input external delay" to "removed constraint",
                        "slack (MET)" to "slack (VIOLATED)",
                        "Path Type: max" to "Path Type: min",
                        "EH_STA_DONE" to "EH_STA_DONE\nEH_STA_DONE"
                    )
                    for ((old, replacement) in variants) {
                        val altered = log.replaceFirst(old, replacement)
                        assertNotEquals(log, altered, old)
                        assertNull(CellTimingReport.slack(altered, records), "$gate $old")
                    }
                    val invert = Regex("""[\^v](?= cell0/)""").replace(log) { if (it.value == "v") "^" else "v" }
                    assertNull(CellTimingReport.slack(invert, records))
                    assertNull(CellTimingReport.slack(log, records.filterNot { it.corner == "typical" }))
                }
                val slow = Intent("slow", Gate.INV, nWidth = 1, pWidth = 2, length = 14)
                val late = timing.verify(slow.build(), Gate.INV)
                assertEquals(Outcome.FAIL, late.status, late.observation + "\n" +
                    late.artifacts.filter { it.name == "timing.log" }.joinToString { repo.cas.text(it.blob) })
                assertTrue(late.measurements.getValue("slack").value < 0)
                assertTrue("Negative setup slack" in late.findings.single().message)
                assertTrue(late.measurements.getValue("maxDelay").value > 800)
                val wrong = timing.verify(Intent("test",Gate.NAND2).build(),Gate.NOR2)
                assertEquals(Outcome.FAIL,wrong.status)
            }
        }
    }
}
