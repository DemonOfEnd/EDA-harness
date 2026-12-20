package eh.vlsi

import eh.kernel.*
import kotlinx.serialization.Serializable

@Serializable
data class MappedGate(val function: Gate, val a: String, val b: String?, val output: String) {
    init {
        ensure(function in setOf(Gate.INV,Gate.NAND2,Gate.NOR2) &&
            (function == Gate.INV) == (b == null) && a != b) { "Invalid mapped gate" }
        listOfNotNull(a,b,output).forEach(::signal)
    }
    val transistorCount get() = if (b == null) 2 else 4
}

/** A topologically ordered, shared two-input logic network. It is not a timing or area measurement. */
@Serializable
data class Mapping(
    val order: List<String>, val outputs: List<String>, val topology: Topology, val steps: List<MappedGate>,
    val method: String = "ordered-cofactors-v1", val schema: Int = SCHEMA
) {
    init {
        ensure(schema == SCHEMA && method == "ordered-cofactors-v1" &&
            order.size in 1..4 && outputs.size in 1..3 && steps.size in 1..256 &&
            (order+outputs).distinct().size == order.size + outputs.size) { "Invalid mapping metadata" }
        val driven = order.toMutableSet()
        val used = outputs.toMutableSet()
        for (gate in steps) {
            ensure(gate.a in driven && (gate.b == null || gate.b in driven) && driven.add(gate.output)) {
                "Mapped gate has a missing input, feedback or multiple drivers"
            }
            ensure(!(gate.function == Gate.NAND2 && topology == Topology.NOR ||
                gate.function == Gate.NOR2 && topology == Topology.NAND)) { "Gate outside selected basis" }
            used += gate.a
            gate.b?.let { used += it }
        }
        ensure(used == driven) { "Undriven output or unused signal" }
    }
    val transistorCount get() = steps.sumOf { it.transistorCount }
    val depth: Int get() {
        val depth = order.associateWith { 0 }.toMutableMap()
        for (gate in steps) depth[gate.output] = 1+maxOf(depth.getValue(gate.a),gate.b?.let(depth::getValue) ?: 0)
        return outputs.maxOf(depth::getValue)
    }

    /** Re-evaluate the independent mapped netlist for each original input word. */
    fun matches(table: FunctionTable): Boolean {
        if (order.toSet() != table.inputs.toSet() || outputs != table.outputs) return false
        return table.rows.indices.all { i ->
            val values = table.inputs.mapIndexed { j, pin -> pin to (i and (1 shl (table.inputs.lastIndex-j)) != 0) }.toMap().toMutableMap()
            for ((function,a,b,y) in steps) {
                val av = values.getValue(a)
                values[y] = when (function) {
                    Gate.INV -> !av
                    Gate.NAND2 -> !(av && values.getValue(b!!))
                    Gate.NOR2 -> !(av || values.getValue(b!!))
                    else -> fail(Code.INTEGRITY,"Invalid mapping basis")
                }
            }
            outputs.mapIndexed { j,y -> values.getValue(y) == (table.rows[i][j] == '1') }.all { it }
        }
    }
}

/**
 * Shannon expansion of a complete truth table. Reuse equal cofactors and gates across outputs,
 * fold constants before lowering and select an input order by transistor count and then logic depth.
 */
internal object TableSynthesis {
    fun map(table: FunctionTable, topology: Topology): Mapping {
        var best: Mapping? = null
        fun explore(order: List<Int>, rest: List<Int>) {
            if (rest.isNotEmpty()) {
                for (i in rest) explore(order+i,rest-i)
                return
            }
            val candidate = Builder(table,topology,order).build()
            val old = best
            if (old == null || candidate.transistorCount < old.transistorCount ||
                candidate.transistorCount == old.transistorCount && candidate.depth < old.depth) best = candidate
        }
        explore(emptyList(),table.inputs.indices.toList())
        val result = checkNotNull(best)
        ensure(result.matches(table),Code.INTEGRITY) { "Mapped network disagrees with specification" }
        return result
    }

    private data class Operation(val kind: Gate, val a: String, val b: String?)
    private data class Cofactor(val level: Int, val bits: String)
    private class Builder(val table: FunctionTable, val topology: Topology, val order: List<Int>) {
        private val nodes = linkedMapOf<Operation,String>()
        private val complements = mutableMapOf("0" to "1","1" to "0")
        private val reduced = mutableMapOf<Cofactor,String>()

        private fun emit(kind: Gate, a: String, b: String? = null): String {
            val op = if (b == null || a < b) Operation(kind,a,b) else Operation(kind,b,a)
            return nodes.getOrPut(op) { "EH_W${nodes.size}" }
        }

        private fun inv(a: String): String = complements[a] ?: emit(Gate.INV,a).also {
            complements[a] = it
            complements[it] = a
        }

        private fun nand(a: String, b: String) = when {
            a == "0" || b == "0" || complements[a] == b -> "1"
            a == "1" -> inv(b)
            b == "1" || a == b -> inv(a)
            else -> emit(Gate.NAND2,a,b)
        }

        private fun nor(a: String, b: String) = when {
            a == "1" || b == "1" || complements[a] == b -> "0"
            a == "0" -> inv(b)
            b == "0" || a == b -> inv(a)
            else -> emit(Gate.NOR2,a,b)
        }

        private fun select(x: String, low: String, high: String): String = when {
            low == high -> low
            low == "0" && high == "1" -> x
            low == "1" && high == "0" -> inv(x)
            topology == Topology.NOR || topology == Topology.STATIC && (low == "1" || high == "1") ->
                nor(nor(x,low),nor(inv(x),high))
            else -> nand(nand(inv(x),low),nand(x,high))
        }

        private fun cofactor(level: Int, bits: String): String {
            if (bits.all { it == bits.first() }) return bits.first().toString()
            return reduced.getOrPut(Cofactor(level,bits)) {
                val half = bits.length / 2
                val low = cofactor(level+1,bits.substring(0,half))
                val high = cofactor(level+1,bits.substring(half))
                select(table.inputs[order[level]],low,high)
            }
        }

        fun build(): Mapping {
            val indices = table.rows.indices.map { word ->
                var index = 0
                order.forEachIndexed { column, input ->
                    val bit = word shr (order.lastIndex-column) and 1
                    index = index or (bit shl (order.lastIndex-input))
                }
                index
            }
            val roots = table.outputs.indices.map { j ->
                cofactor(0,indices.joinToString("") { i -> table.rows[i][j].toString() })
            }
            val names = mutableMapOf<String,String>()
            val outputs = mutableListOf<MappedGate>()
            for ((index,root) in roots.withIndex()) {
                val y = table.outputs[index]
                // Inputs and duplicate output functions need distinct driven export nets.
                if (root in table.inputs || roots.count { it == root } > 1)
                    outputs += MappedGate(Gate.INV,inv(root),null,y)
                else names[root] = y
            }
            fun wire(name: String) = names[name] ?: name
            val candidates = nodes.map { (op,y) ->
                MappedGate(op.kind,wire(op.a),op.b?.let(::wire),wire(y))
            } + outputs.map { it.copy(a = wire(it.a)) }
            val needed = table.outputs.toMutableSet()
            val live = candidates.asReversed().filter { gate ->
                (gate.output in needed).also { used ->
                    if (used) {
                        needed += gate.a
                        gate.b?.let { needed += it }
                    }
                }
            }.asReversed()
            return Mapping(order.map(table.inputs::get),table.outputs,topology,live)
        }
    }
}
