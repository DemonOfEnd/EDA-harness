package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class FormalTest {
    @TempDir lateinit var root: Path

    @Test fun trueAndFalseWitnesses() {
        val project = Path.of(System.getProperty("harness.root"))
        Repository(root, 256L * MIB, VlsiPolicies).use { repo ->
            val limits = Limits(1, 768, 256, 8)
            ProcessRunner(Governor(root, limits), Tools(listOf(project.resolve(".work/bin")))).use { runner ->
                val formal = Formal(repo, runner, Cancellation(240))
                for (properties in listOf(false, true)) {
                    for (gate in listOf(Gate.INV, Gate.MUX2, Gate.FULL_ADDER, Gate.NAND2)) {
                        val design = Intent("c", gate).build()
                        val contract = if (gate == Gate.NAND2) Gate.NOR2 else gate
                        val check = formal.prove(design, contract, properties)
                        val expected = if (gate == contract) Outcome.PASS else Outcome.FAIL
                        assertEquals(expected, check.status, "$gate $properties " +
                            repo.cas.text(check.artifacts.single { it.name.endsWith(".log") }.blob).takeLast(1400))
                        assertEquals(gate != contract, check.artifacts.any { it.name.endsWith(".vcd") && it.blob.bytes > 0 })
                    }
                }
            }
        }
    }
}
