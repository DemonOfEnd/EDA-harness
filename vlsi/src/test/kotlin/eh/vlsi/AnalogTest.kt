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

    @Test fun waveformAgreesWithAllMeasurements() {
        val project = Path.of(System.getProperty("harness.root"))
        Repository(root, 256L * MIB, VlsiPolicies).use { repo ->
            ProcessRunner(Governor(root, Limits(1,768,256,8)), testTools(project)).use { runner ->
                val circuit = Intent("cell", Gate.INV).build()
                val check = Analog(repo, runner, Cancellation(90)).check(circuit, Gate.INV, false)
                assertEquals(Outcome.PASS, check.status, check.observation)
                val deck = LevelOne.deck(circuit, Gate.INV, LevelOne.nominal)
                fun raw(ext: String) = repo.cas.text(check.artifacts.single { it.name == "typical.$ext" }.blob)
                val trace = raw("dat")
                val log = raw("log")
                fun matches(report: String = log, data: String = trace): Boolean {
                    return TransientTrace.matches(report, data.reader().buffered(), deck, Cancellation(90))
                }
                assertTrue(matches())
                for ((name,value) in mapOf("iavg" to "-2.0e-06", "vo_0_0" to "3.17", "ts_1" to "1.008e-08")) {
                    val altered = Regex("""(?m)^$name\s*=\s*\S+""").replace(log, "$name = $value")
                    assertNotEquals(log, altered)
                    assertFalse(matches(altered), name)
                }
                assertFalse(matches(log + "iavg = -2.0e-06\n"))
                assertFalse(matches(log.replace("from=  5.", "from=  3.")))
                assertFalse(matches(log.replace("to=  1.", "to=  2.")))
                assertFalse(matches(log + "vo_4_0 = 0.0\n"))
                assertFalse(matches(data = trace.replace("v(q0)", "v(q3)")))
                fun change(index: Int, column: Int, value: String): String {
                    val rows = trace.lines().toMutableList()
                    val row = rows[index].trim().split(Regex("""\s+""")).toMutableList()
                    row[column] = value
                    rows[index] = row.joinToString(" ")
                    return rows.joinToString("\n")
                }
                assertFalse(matches(data = change(2, 0, "0")))
                assertFalse(matches(data = change(2, 1, "1.0")))
                assertFalse(matches(data = change(4000, 3, "-1.0e-4")))
                assertFalse(matches(data = change(4200, 2, "NaN")))
                val token = Cancellation(90)
                val pvt = Analog(repo, runner, token).check(circuit, Gate.INV, true, check)
                val evidence = listOf(check, pvt)
                assertTrue(TransientTrace.validPvt(repo.cas, evidence, circuit, Gate.INV, token))
                val altered = pvt.measurements + ("averagePower" to Quantity(1.0, "uW"))
                assertFalse(TransientTrace.validPvt(repo.cas, listOf(check, pvt.copy(measurements = altered)),
                    circuit, Gate.INV, token))
                val other = Intent("cell", Gate.INV, nWidth = 4).build()
                assertFalse(TransientTrace.validPvt(repo.cas, evidence, other, Gate.INV, token))
                assertEquals(Outcome.ERROR, Analog(repo, runner, token).check(other, Gate.INV, true, check).status)
            }
        }
    }

    @Test fun measureRealTransients() {
        val project = Path.of(System.getProperty("harness.root"))
        Repository(root, 256L * MIB, VlsiPolicies).use { repo ->
            val limits = Limits(1, 768, 256, 8)
            ProcessRunner(Governor(root, limits), testTools(project)).use { runner ->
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
