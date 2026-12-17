package eh.thermal

import eh.kernel.*
import kotlinx.serialization.json.*
import kotlin.math.sqrt

/** Conductance matrix for temperature rise above ambient, solved by Cholesky factorization. */
object SteadyState {
    fun solve(input: Network, check: () -> Unit = {}): Solution {
        val n = input.nodes.size
        val index = input.nodes.withIndex().associate { it.value.id to it.index }
        val a = Array(n) { DoubleArray(n) }
        input.nodes.forEachIndexed { i,node -> node.sinkKPerW?.let { a[i][i] = 1.0 / it } }
        for (link in input.links) {
            val p = index.getValue(link.a)
            val q = index.getValue(link.b)
            val g = 1.0 / link.resistanceKPerW
            a[p][p] += g
            a[q][q] += g
            a[p][q] -= g
            a[q][p] -= g
        }
        val l = Array(n) { DoubleArray(n) }
        val y = DoubleArray(n)
        val rise = DoubleArray(n)
        for (i in 0 until n) {
            check()
            for (j in 0..i) {
                var value = a[i][j]
                for (k in 0 until j) value -= l[i][k] * l[j][k]
                if (i == j) {
                    ensure(value.isFinite() && value > 0.0,Code.ENGINE_ERROR) { "Conductance matrix lost positive definiteness" }
                    l[i][i] = sqrt(value)
                } else l[i][j] = value / l[j][j]
            }
            var value = input.nodes[i].powerW
            for (j in 0 until i) value -= l[i][j] * y[j]
            y[i] = value / l[i][i]
        }
        for (i in n-1 downTo 0) {
            var value = y[i]
            for (j in i+1 until n) value -= l[j][i] * rise[j]
            rise[i] = value / l[i][i]
        }
        return Solution(index.mapValues { input.ambientK + rise[it.value] })
    }
}

class ThermalBackend : Backend {
    override fun capabilities() = Capabilities("thermal-steady","1",true,setOf("thermal"),
        setOf("thermal-network","temperatures"),setOf("solve"),setOf("eh-thermal-json"),
        setOf("eh-temperatures-json"),emptySet(),Resources(1,32,1,1),setOf("JVM17"),Isolation.IN_PROCESS)

    override fun execute(operation: String, arguments: JsonObject, artifacts: ArtifactPort): JsonObject {
        ensure(operation == "solve" && arguments.isEmpty()) { "Invalid thermal operation" }
        val network = Canonical.parse<Network>(artifacts.read("network.json",262144).decodeToString(throwOnInvalidSequence=true))
        val solved = SteadyState.solve(network,artifacts::checkCancelled)
        val file = artifacts.write("temperatures.json",Canonical.text(solved).toByteArray(),"application/json","temperatures")
        return buildJsonObject { put("temperatures",file.blob.hash); put("nodes",network.nodes.size) }
    }
}
