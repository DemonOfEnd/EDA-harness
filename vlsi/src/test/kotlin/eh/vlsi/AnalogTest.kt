package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class AnalogTest {
    @TempDir lateinit var root: Path

    @Test fun incompleteAndInvalidEvidence() {
        val corner = LevelOne.nominal
        val deck = LevelOne.deck(Intent("test", Gate.INV).build(), Gate.INV, corner)
        assertEquals(Outcome.ERROR, LevelOne.analyze("",true,deck,corner).status)
        val incomplete = "Measurements for Transient Analysis\nvo_0_0 = 3.3\nngspice-47 done\n"
        assertEquals(Outcome.ERROR, LevelOne.analyze(incomplete,true,deck,corner).status)
        assertEquals(Outcome.ERROR, LevelOne.analyze(incomplete.replace("3.3","NaN"),true,deck,corner).status)
        assertEquals(Outcome.FAIL, LevelOne.analyze(incomplete.replace("3.3","0.1"),true,deck,corner).status)
        assertEquals(Outcome.ERROR, LevelOne.analyze(incomplete,false,deck,corner).status)
    }

    @Test fun measureRealTransients() {
        val project = Path.of(System.getProperty("harness.root"))
        Repository(root, 256L * MIB, VlsiPolicies).use { repo ->
            val limits = Limits(1, 768, 256, 8)
            ProcessRunner(Governor(root, limits), Tools(listOf(project.resolve(".work/bin")))).use { runner ->
                val analog = Analog(repo, runner, Cancellation(240))
                for (gate in Gate.entries) {
                    val design = Intent("cell", gate).build()
                    val nominal = analog.check(design, gate, false)
                    for (check in listOf(nominal, analog.check(design, gate, true, nominal))) {
                        assertEquals(Outcome.PASS, check.status, buildString {
                            append("$gate ${check.observation}\n")
                            for (a in check.artifacts.filter { it.name.endsWith(".log") }) append(repo.cas.text(a.blob).takeLast(1300))
                        })
                        assertTrue(check.measurements.getValue("delay").value > 0.0)
                        assertTrue(check.measurements.getValue("averagePower").value > 0.0)
                        assertEquals(if (check.name == "pvt") 3 else 1, check.artifacts.count { it.representation == "waveform" })
                        if (check.name == "pvt") {
                            assertEquals(nominal.measurements["delay"], check.measurements["typical.delay"])
                            assertTrue(check.measurements.getValue("delay").value >= nominal.measurements.getValue("delay").value)
                        }
                    }
                }
                val wrong = analog.check(Intent("wrong", Gate.NAND2).build(), Gate.NOR2, false)
                assertEquals(Outcome.FAIL, wrong.status)
            }
        }
    }
}
