package eh.thermal

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.random.Random

class ThermalTest {
    @TempDir lateinit var root: Path

    private val sample = Network("package",300.0,340.0,
        listOf(Node("die",2.0),Node("case",1.0,8.0)),listOf(Link("case","die",4.0)))

    @Test fun seriesAndParallelClosedForms() {
        val series = SteadyState.solve(sample).temperatureK
        assertEquals(332.0,series.getValue("die"),1e-10)
        assertEquals(324.0,series.getValue("case"),1e-10)
        val parallel = sample.copy(nodes=listOf(Node("die",4.0,2.0),Node("case",0.0,4.0)))
        val high = SteadyState.solve(parallel).temperatureK
        assertEquals(306.4,high.getValue("die"),1e-10)
        assertEquals(303.2,high.getValue("case"),1e-10)
        val expected = ThermalReference.solve(sample,true) {}
        assertEquals(305+32*1.21,expected.getValue("die"),1e-10)
    }

    @Test fun randomNetworksAgainstDecimalReference() {
        val rng = Random(260128)
        repeat(40) { trial ->
            val count = if (trial == 0) 64 else rng.nextInt(1,20)
            val nodes = List(count) { i ->
                Node("n$i",rng.nextDouble(0.0,5.0),if (i == 0 || rng.nextBoolean()) rng.nextDouble(.1,10.0) else null)
            }
            val links = (1 until count).map { i ->
                Link("n$i","n${rng.nextInt(i)}",rng.nextDouble(.1,10.0))
            }.toMutableList()
            repeat(count) {
                val a = nodes.random(rng).id
                val b = nodes.random(rng).id
                if (a != b && links.none { setOf(it.a,it.b) == setOf(a,b) }) links += Link(a,b,1.0)
            }
            val net = Network("sample",295.75,1000.0,nodes.shuffled(rng),links)
            val answer = SteadyState.solve(net)
            val expected = ThermalReference.solve(net,false) {}
            val hot = ThermalReference.solve(net,true) {}
            for ((id,value) in answer.temperatureK) {
                assertEquals(expected.getValue(id),value,1e-7)
                assertEquals(300.75 + 1.21*(value-295.75),hot.getValue(id),1e-7)
            }
            assertTrue(ThermalReference.balance(net,answer).getValue("maxResidualW") < 1e-8)
            val reversed = net.copy(nodes=net.nodes.reversed(),links=net.links.map { it.copy(a=it.b,b=it.a) })
            assertEquals(net.ordered(),reversed.ordered())
        }
    }

    @Test fun malformedGeometryAndUnanchoredComponents() {
        assertThrows(HarnessFailure::class.java) { sample.copy(links=emptyList()) }
        assertThrows(HarnessFailure::class.java) { sample.copy(links=sample.links + Link("die","case",5.0)) }
        assertThrows(HarnessFailure::class.java) { sample.copy(links=sample.links + Link("die","unknown",1.0)) }
        assertThrows(HarnessFailure::class.java) { Node("invalid",Double.NaN) }
        assertThrows(HarnessFailure::class.java) { Node("invalid",1.0,-2.0) }
        assertThrows(HarnessFailure::class.java) { sample.copy(nodes=sample.nodes + Node("orphan",0.0)) }
    }

    @Test fun discoveryCompatibilityAndIsolation() {
        val registry = Registry.discover(emptyList())
        val adapter = ThermalBackend()
        assertEquals(adapter.capabilities(),registry.list().single { it.id == "thermal-steady" })
        assertEquals(Code.CONFLICT, assertThrows(HarnessFailure::class.java) { Registry.discover(listOf(adapter)) }.code)
        val incompatible = object : Backend by adapter {
            override fun capabilities() = adapter.capabilities().copy(api=SCHEMA+1)
        }
        assertEquals(Code.UNSUPPORTED, assertThrows(HarnessFailure::class.java) { Registry(listOf(incompatible)) }.code)
        Repository(root,32*MIB,ThermalPolicies).use { r ->
            val port = FilesPort(r.cas,Cancellation(60))
            for (id in listOf("nonexistent","thermal-steady")) {
                assertEquals(Code.UNSUPPORTED,assertThrows(HarnessFailure::class.java) {
                    registry.invoke(id,"unsupported",JsonObject(emptyMap()),port)
                }.code)
            }
            val token = Cancellation(90)
            val d = ThermalDomain(r,registry,Governor(root,Limits(1,192,64,2)),token)
            val rev = d.create("test",null,sample)
            val standard = ThermalPolicies.forDomain("thermal",Mode.STANDARD)
            assertTrue(d.verify(rev,standard).accepted())
            val hot = d.verify(rev,ThermalPolicies.forDomain("thermal",Mode.SIGN_OFF))
            assertFalse(hot.accepted())
            assertEquals(Outcome.FAIL,hot.checks.single { it.name=="hot-corner" }.status)
            fun replace(solution: Solution) = rev.copy(artifacts = rev.artifacts.map {
                if (it.name == "temperatures.json") it.copy(blob=r.cas.json(solution)) else it
            })
            val broken = d.verify(replace(Solution(mapOf("case" to 324.0,"die" to 311.0))),standard)
            assertEquals(setOf("reference-solve","power-balance"),broken.checks.filter { it.status == Outcome.FAIL }.map { it.name }.toSet())
            val missing = d.verify(replace(Solution(mapOf("case" to 324.0))),standard)
            assertFalse(missing.accepted())
            assertEquals(3,missing.checks.count { it.status == Outcome.NOT_RUN })
            assertEquals(Code.POLICY,assertThrows(HarnessFailure::class.java) {
                d.verify(rev,standard.copy(required=listOf("model")))
            }.code)
            token.cancel()
            assertEquals(Code.CANCELLED,assertThrows(HarnessFailure::class.java) { d.create("test",null,sample) }.code)
        }
    }
}
