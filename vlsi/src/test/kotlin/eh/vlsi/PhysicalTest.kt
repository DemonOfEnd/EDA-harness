package eh.vlsi

import eh.electric.GdsGuard
import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

class PhysicalTest {
    @TempDir lateinit var root: Path

    @Test fun physicalProofAndNegativeControls() {
        val project = Path.of(System.getProperty("harness.root"))
        val jar = project.resolve("vendor/electric/electric-9.08.1.jar")
        Repository(root,256L*MIB,VlsiPolicies).use { repo ->
            val limits = Limits(1,768,256,8)
            ProcessRunner(Governor(root,limits),testTools(project)).use { runner ->
                repo.open("demo")
                val token = Cancellation(360)
                val vlsi = VlsiDomain(repo,runner,jar,token)
                val ref = vlsi.create("demo",null,Intent("cell",Gate.INV),layout = true)
                val pub = repo.mutate("demo",null,"p1",ref.hash(),Mode.STANDARD,vlsi) { ref }
                val evidence = repo.evidence("demo",pub.proof)
                assertTrue(evidence.policy.required.containsAll(Physical.required))
                assertTrue(evidence.accepted())
                val gds = ref.artifact("layout.gds")
                val data = repo.cas.bytes(gds.blob,1024*1024)
                val shapes = GdsGuard.parse(data)
                assertEquals(100,shapes.size)
                val checker = Physical(repo,vlsi.electric,token)
                val index = repo.cas.decode<LayoutIR>(ref.artifact("layout.json").blob)
                val files = evidence.checks.filter { it.name in Physical.required }
                    .flatMap { it.artifacts }.distinctBy { it.name }
                fun reject(name: String, alter: (ByteArray) -> ByteArray) {
                    val file = files.single { it.name == name }
                    val replacement = file.copy(blob = repo.cas.put(alter(repo.cas.bytes(file.blob,1024*1024))))
                    assertNotEquals(file.blob, replacement.blob)
                    val altered = FilesPort(repo.cas,token,files - file + replacement)
                    val error = assertThrows(HarnessFailure::class.java) { checker.checkReports(index,altered) }
                    assertEquals(Code.ENGINE_ERROR,error.code)
                }
                // A different but valid MoCMOS layer preserves every reported count.
                reject("native.gds") { bytes ->
                    val start = bytes.toString(Charsets.ISO_8859_1).indexOf("\u0000\u0006\r\u0002")
                    assertTrue(start > 0)
                    bytes[start+5] = if (bytes[start+5].toInt() == 46) 45 else 46
                    assertEquals(100,GdsGuard.parse(bytes).size)
                    bytes
                }
                reject("roundtrip.gds") { it.copyOf(100) }
                reject("gds.tsv") { it + it }
                reject("ncc.tsv") { it + "ncc\tfalse\ttrue\ttrue\tfalse\n".toByteArray() }
                reject("layout-drc.tsv") { it + "unexpected diagnostic\n".toByteArray() }
                reject("electric-layout-check.log") { it.decodeToString().replace("sizes match","sizes differ").toByteArray() }
                assertThrows(IOException::class.java) { GdsGuard.parse(data.copyOf(data.size / 2)) }
                assertThrows(IOException::class.java) { GdsGuard.parse(data + 1.toByte()) }
                assertThrows(IOException::class.java) { GdsGuard.parse(data.clone().apply { set(2,10) }) }
                val layout = ref.artifact("layout.jelib")
                val original = repo.cas.text(layout.blob)
                fun check(altered: String): FilesPort {
                    assertNotEquals(original,altered)
                    val port = FilesPort(repo.cas,token,listOf(ref.artifact("design.jelib"),gds,
                        layout.copy(blob=repo.cas.put(altered))))
                    vlsi.electric.execute("layout-check",buildJsonObject {},port)
                    assertTrue("false" in port.text("gds.tsv"))
                    return port
                }
                val size = check(original.replace("NN-Transistor|nmos@0||0|24||||","NN-Transistor|nmos@0||0|24|2|||"))
                assertEquals("ncc\tfalse\ttrue\ttrue\tfalse",size.text("ncc.tsv").trim())
                val spacing = check(original.replace("|15|30", "|5|30").replace("|15|-20","|5|-20"))
                assertTrue(spacing.text("layout-drc.tsv").lineSequence().first().split('\t')[1].toInt() > 0)
                val mux = vlsi.create("demo",ref.hash(),Intent("mux",Gate.MUX2),layout = true)
                val ev = repo.evaluate(mux,Mode.STANDARD,vlsi)
                assertTrue(ev.accepted(), ev.checks.filterNot { it.status == Outcome.PASS }.toString())
                val rejected = assertThrows(HarnessFailure::class.java) {
                    repo.mutate("demo",pub.revision,"altered",sha256("altered"),Mode.STANDARD,vlsi) {
                        vlsi.importNative("demo",pub.revision,Gate.INV,
                            repo.cas.bytes(ref.artifact("design.jelib").blob,1024*1024),gds=repo.cas.bytes(mux.artifact("layout.gds").blob,1024*1024))
                    }
                }
                assertEquals(Code.VERIFICATION_FAILED,rejected.code)
                val failed = repo.evidence("demo",rejected.details!!.getValue("proof").jsonPrimitive.content)
                assertEquals(Outcome.FAIL,failed.checks.single { it.name == "gds-roundtrip" }.status)
                assertEquals(pub.revision,repo.head("demo").revision)
            }
        }
    }
}
