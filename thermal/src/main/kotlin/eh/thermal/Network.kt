package eh.thermal

import eh.kernel.*
import kotlinx.serialization.Serializable

@Serializable
data class Node(val id: String, val powerW: Double, val sinkKPerW: Double? = null) {
    init {
        key(id)
        ensure(powerW in 0.0..10_000.0 && (sinkKPerW == null || sinkKPerW in 0.01..1000.0)) {
            "Expected finite nonnegative watts and a positive sink resistance in K/W"
        }
    }
}

@Serializable
data class Link(val a: String, val b: String, val resistanceKPerW: Double) {
    init {
        key(a)
        key(b)
        ensure(a != b && resistanceKPerW in 0.01..1000.0) { "Invalid thermal link" }
    }
    fun ordered() = if (a < b) this else copy(a=b,b=a)
}

@Serializable
data class Network(val name: String, val ambientK: Double, val limitK: Double, val nodes: List<Node>,
                   val links: List<Link>, val schema: Int = SCHEMA) {
    init {
        key(name)
        ensure(schema == SCHEMA && ambientK in 1.0..1000.0 && limitK in ambientK..2000.0) {
            "Invalid temperature range in kelvin"
        }
        val names = nodes.map { it.id }.toSet()
        ensure(nodes.size in 1..64 && nodes.size == names.size && links.size <= 512 &&
            links.all { it.a in names && it.b in names } &&
            links.map { it.ordered().let { link -> link.a to link.b } }.distinct().size == links.size) {
            "Expected unique nodes, known endpoints and at most one resistor per unordered pair"
        }
        val reachable = nodes.filter { it.sinkKPerW != null }.map { it.id }.toMutableSet()
        do {
            val n = reachable.size
            for (e in links) {
                if (e.a in reachable) reachable.add(e.b)
                if (e.b in reachable) reachable.add(e.a)
            }
        } while (n != reachable.size)
        ensure(reachable == names) { "Each connected component needs a thermal path to ambient" }
    }

    fun ordered() = copy(nodes=nodes.sortedBy { it.id },links=links.map { it.ordered() }.sortedWith(compareBy(Link::a,Link::b)))
}

@Serializable
data class Solution(val temperatureK: Map<String,Double>, val schema: Int = SCHEMA) {
    init {
        ensure(schema == SCHEMA && temperatureK.size in 1..64 && temperatureK.values.all { it.isFinite() && it > 0.0 }) {
            "Nonphysical or missing temperature"
        }
        temperatureK.keys.forEach(::key)
    }
}

@Serializable
data class Model(
    val physics: String = "steady-state conduction with constant positive resistances and fixed ambient",
    val powerUnit: String = "W", val resistanceUnit: String = "K/W", val temperatureUnit: String = "K",
    val limitations: String = "No transient, geometry, radiation or temperature dependent properties",
    val version: String = "1"
)
