package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class FormalTest {
    @TempDir lateinit var root: Path

    private fun completePartition(repo: Repository, gate: CellFunction, check: Check) {
        val artifact = check.artifacts.single { it.name == "eqy-partition.json" }
        val descriptor = Canonical.codec.parseToJsonElement(repo.cas.text(artifact.blob)).jsonObject
            .getValue("partition").jsonObject
        val inputs = descriptor.getValue("inbits").jsonObject
        val outputs = descriptor.getValue("outbits").jsonObject
        fun bits(ports: JsonObject, key: String) = ports.getValue(key).jsonArray.map { it.jsonPrimitive.int }.sorted()
        assertEquals(setOf("i"), inputs.keys)
        assertEquals(gate.inputs.indices.toList(), bits(inputs, "i"))
        assertEquals(setOf("o","drive_fault"), outputs.keys)
        assertEquals(gate.outputs.indices.toList(), bits(outputs, "o"))
        assertEquals(listOf(0), bits(outputs, "drive_fault"))
        assertTrue(descriptor.getValue("crossbits").jsonObject.isEmpty())
    }

    @Test fun brokenRailsCannotPassFormalProofs() {
        val project = Path.of(System.getProperty("harness.root"))
        Repository(root, 256L * MIB, VlsiPolicies).use { repo ->
            ProcessRunner(Governor(root, Limits(1,768,256,8)), testTools(project)).use { runner ->
                val token = Cancellation(240)
                val electricJar = project.resolve("vendor/electric/electric-9.08.1.jar")
                val domain = VlsiDomain(repo, runner, electricJar, token)
                val sat = Digital(repo, runner, token)
                val formal = Formal(repo, runner, token)
                for ((gate, type, stuck) in listOf(
                    Triple(Gate.INV, Polarity.N, "GND"), Triple(Gate.BUFFER, Polarity.N, "VDD"),
                    Triple(Gate.NAND2, Polarity.N, "GND"), Triple(Gate.NOR2, Polarity.P, "VDD")
                )) {
                    val design = Intent("c", gate).build()
                    val broken = design.copy(devices = design.devices.map {
                        if (it.type == type && it.gate == "A") it.copy(gate = stuck) else it
                    })
                    assertEquals(1, (broken.devices - design.devices.toSet()).size)
                    val candidate = domain.create("rails", null, Intent("c", gate), broken)
                    val extracted = domain.circuit(candidate)
                    assertEquals(broken.normalized(), extracted)
                    val result = sat.formal(extracted, gate)
                    assertEquals(Outcome.FAIL, result.status, "$gate $stuck ${result.observation}")
                    assertTrue(result.artifacts.single { it.name == "witness.json" }.blob.bytes > 0)
                    assertTrue("drive_fault=1" in result.observation)
                    for (properties in listOf(false, true)) {
                        val check = formal.prove(extracted, gate, properties)
                        assertEquals(Outcome.FAIL, check.status, "$gate $stuck $properties " +
                            repo.cas.text(check.artifacts.single { it.name.endsWith(".log") }.blob).takeLast(1400))
                        if (!properties) completePartition(repo, gate, check)
                        assertTrue(check.artifacts.any { it.name.endsWith(".vcd") && it.blob.bytes > 0 })
                    }
                }
            }
        }
    }

    @Test fun trueAndFalseWitnesses() {
        val project = Path.of(System.getProperty("harness.root"))
        Repository(root, 256L * MIB, VlsiPolicies).use { repo ->
            val limits = Limits(1, 768, 256, 8)
            ProcessRunner(Governor(root, limits), testTools(project)).use { runner ->
                val formal = Formal(repo, runner, Cancellation(240))
                for (properties in listOf(false, true)) {
                    for (gate in listOf(Gate.INV, Gate.MUX2, Gate.FULL_ADDER, Gate.NAND2)) {
                        val design = Intent("c", gate).build()
                        val contract = if (gate == Gate.NAND2) Gate.NOR2 else gate
                        val check = formal.prove(design, contract, properties)
                        val expected = if (gate == contract) Outcome.PASS else Outcome.FAIL
                        assertEquals(expected, check.status, "$gate $properties " +
                            repo.cas.text(check.artifacts.single { it.name.endsWith(".log") }.blob).takeLast(1400))
                        if (!properties) completePartition(repo, contract, check)
                        assertEquals(gate != contract, check.artifacts.any { it.name.endsWith(".vcd") && it.blob.bytes > 0 })
                    }
                }
            }
        }
    }
}
