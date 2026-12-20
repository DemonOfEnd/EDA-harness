package eh.vlsi

import eh.kernel.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class LogicRow(val input: String, val output: String, val violations: List<String>)

@Serializable
data class LogicTable(val inputs: List<String>, val outputs: List<String>, val rows: List<LogicRow>,
                      val method: String = "bidirectional-static-switch-v1") {
    init {
        ensure(method == "bidirectional-static-switch-v1" && inputs.size in 1..12 && outputs.size in 1..32 &&
            (inputs+outputs).distinct().size == inputs.size + outputs.size && rows.size == (1 shl inputs.size)) {
            "Invalid logic table interface or coverage"
        }
        (inputs+outputs).forEach(::signal)
        ensure(rows.withIndex().all { (i,row) ->
            row.input == i.toString(2).padStart(inputs.size,'0') && row.output.length == outputs.size &&
                row.output.all { it in "01xz" } && (row.output.all { it in "01" } || row.violations.isNotEmpty())
        }) { "Malformed, reordered or ambiguous logic vector" }
    }
    fun matches(gate: CellFunction) = inputs == gate.inputs && outputs == gate.outputs &&
        rows.map { it.output } == gate.truth() && rows.all { it.violations.isEmpty() }
}

/** Independent fixed-point conduction analysis. A floating node is never interpreted as zero. */
object Conduction {
    fun evaluate(circuit: Circuit, gate: CellFunction): LogicTable {
        ensure(circuit.ports == gate.interfacePorts()) { "Native exports do not implement the specified interface" }
        val nets = circuit.nets()
        val gates = circuit.devices.map { it.gate }.toSet()
        val rows = gate.truth().indices.map { row ->
            val vector = row.toString(2).padStart(gate.inputs.size, '0')
            val known = mutableMapOf("GND" to '0', "VDD" to '1')
            gate.inputs.forEachIndexed { index, name -> known[name] = vector[index] }
            val violations = sortedSetOf<String>()
            for (round in 0..nets.size) {
                val parent = nets.associateWith { it }.toMutableMap()
                fun root(net: String): String {
                    var r = net
                    while (parent.getValue(r) != r) r = parent.getValue(r)
                    return r
                }
                for (m in circuit.devices) {
                    if (known[m.gate] == if (m.type == Polarity.P) '0' else '1') parent[root(m.source)] = root(m.drain)
                }
                val supply = mutableMapOf<String, Char>()
                for (net in listOf("VDD", "GND") + gate.inputs) {
                    val connected = root(net)
                    val value = known.getValue(net)
                    if (supply.put(connected, value)?.let { it != value } == true) {
                        violations += "CONTENTION:$connected"
                        supply[connected] = 'x'
                    }
                }
                var changed = false
                for (net in nets) {
                    val value = supply[root(net)] ?: continue
                    if (value != 'x' && net !in known) {
                        known[net] = value
                        changed = true
                    }
                }
                if (!changed || violations.isNotEmpty()) break
            }
            (gates + gate.outputs).filterNot { it in known }.forEach { violations += "FLOATING:$it" }
            LogicRow(vector, gate.outputs.map { known[it] ?: 'z' }.joinToString(""), violations.toList())
        }
        return LogicTable(gate.inputs, gate.outputs, rows)
    }

    fun erc(circuit: Circuit, table: LogicTable): List<String> {
        val findings = sortedSetOf<String>()
        val counts = circuit.devices.flatMap { listOf(it.gate, it.source, it.drain) }.groupingBy { it }.eachCount()
        counts.filter { (net, count) -> net !in circuit.ports && count < 2 }.keys.forEach { findings += "DANGLING:$it" }
        for (m in circuit.devices) {
            if (m.gate in setOf(m.source, m.drain)) findings += "GATE_CHANNEL_ALIAS:${m.id}"
            if (circuit.ports[m.source] == Port.IN || circuit.ports[m.drain] == Port.IN) findings += "INPUT_DRIVEN:${m.id}"
            if ((m.type == Polarity.P && "GND" in listOf(m.source, m.drain)) ||
                (m.type == Polarity.N && "VDD" in listOf(m.source, m.drain))) findings += "INCORRECT_RAIL:${m.id}"
        }
        table.rows.forEach { row -> row.violations.forEach { findings += "${row.input}:$it" } }
        return findings.toList()
    }
}

@Serializable
data class ArchitectureIR(val top: String, val function: CellFunction, val ports: Map<String, Port>,
                          val topology: String, val truth: List<String>) {
    init {
        signal(top)
        ensure(ports == function.interfacePorts() && truth == function.truth() &&
            (topology == "EXPLICIT" || Topology.entries.any { it.name == topology })) { "Architecture violates functional intent" }
        if (topology != "EXPLICIT") Intent(top,function,topology=Topology.valueOf(topology))
    }
}

@Serializable
data class TechnologyIR(val name: String = "educational-mocmos", val version: String = "9.08-level1-v1",
                        val lambda: Quantity = Quantity(200.0, "nm"),
                        val supply: Quantity = Quantity(3.3, "V"), val load: Quantity = Quantity(10.0, "fF"),
                        val process: String = "illustrative LEVEL=1 models, no fabrication PDK") {
    init {
        key(name)
        ensure(version.isNotBlank() && process.isNotBlank() && lambda.unit == "nm" && supply.unit == "V" &&
            load.unit == "fF" && listOf(lambda,supply,load).all { it.value > 0 }) { "Invalid technology units or values" }
    }
}

@Serializable
data class ConstraintsIR(val requiredOutputs: List<String>, val expectedRows: List<String>,
                         val maxDelayPs: Double? = null, val maxPowerUw: Double? = null) {
    init {
        requiredOutputs.forEach(::signal)
        ensure(requiredOutputs.size in 1..32 && requiredOutputs.distinct() == requiredOutputs &&
            expectedRows.size in 2..4096 && Integer.bitCount(expectedRows.size) == 1 && expectedRows.all { row -> row.length == requiredOutputs.size && row.all { it == '0' || it == '1' } }) {
            "Invalid functional requirements"
        }
        listOfNotNull(maxDelayPs, maxPowerUw).forEach { ensure(it.isFinite() && it > 0) { "Invalid electrical constraint" } }
    }
}

object CircuitGraph {
    fun build(circuit: Circuit, spec: Intent, technology: Technology, files: List<Artifact>,
              transforms: List<Transformation>, hierarchy: Hierarchy?): Graph {
        val vertices = mutableListOf<Vertex>()
        val edges = linkedSetOf<Edge>()
        fun vertex(id: String, kind: String, label: String, vararg attrs: Pair<String, String>) {
            vertices += Vertex(id, kind, label, buildJsonObject { attrs.forEach { put(it.first, it.second) } })
        }
        fun link(src: String, rel: String, dst: String) { edges += Edge(src, rel, dst) }
        vertex("top", "cell", circuit.name, "function" to spec.gate.contractId)
        vertex("tech", "technology", technology.id, "version" to technology.version, "sha256" to technology.manifest)
        vertex("truth", "constraint", "Exhaustive truth table", "rows" to spec.gate.truth().size.toString())
        link("top", "uses", "tech")
        link("top", "constrainedBy", "truth")
        for (net in circuit.nets()) {
            vertex("net/$net", "net", net)
            link("top", "contains", "net/$net")
        }
        circuit.ports.forEach { (name, type) ->
            vertex("port/$name", "port", name, "direction" to type.name)
            link("top", "contains", "port/$name")
            if (type == Port.OUT) link("net/$name", "signal", "port/$name")
            else link("port/$name", "signal", "net/$name")
        }
        val owners = mutableMapOf<String,String>()
        if (hierarchy != null) {
            val defs = hierarchy.leaves.associateBy { it.name }
            for (leaf in hierarchy.leaves) {
                val id = "cell/${leaf.name}"
                vertex(id,"subcell",leaf.name,"devices" to leaf.devices.size.toString())
                link(id,"uses","tech")
                link(id,"definedIn","file/hierarchy.tsv")
            }
            for (u in hierarchy.uses) {
                val parent = "instance/${u.id}"
                vertex(parent,"cell-instance",u.id,"cell" to u.prototype)
                link("top","contains",parent)
                link(parent,"instanceOf","cell/${u.prototype}")
                val leaf = defs.getValue(u.prototype)
                for (m in leaf.devices) owners[u.device(m.id)] = parent
                for ((pin,net) in u.pins) {
                    val terminal = "$parent/$pin"
                    vertex(terminal,"cell-port",pin,"direction" to leaf.ports.getValue(pin).name)
                    link(parent,"contains",terminal)
                    link(terminal,"connects","net/$net")
                }
            }
        }
        for (m in circuit.devices) {
            val device = "device/${m.id}"
            vertex(device, "instance", m.id, "primitive" to "${m.type}MOS")
            link(owners[m.id] ?: "top", "contains", device)
            link(device, "uses", "tech")
            for ((terminal, net) in mapOf("gate" to m.gate, "source" to m.source, "drain" to m.drain)) {
                val id = "$device/$terminal"
                vertex(id, "terminal", terminal)
                link(device, "contains", id)
                link(id, "connects", "net/$net")
                if (terminal == "drain") link(device, "signal", "net/$net")
                else link("net/$net", "signal", device)
            }
            for ((param, value) in mapOf("width" to m.width, "length" to m.length)) {
                vertex("$device/$param", "parameter", param, "value" to value.toString(), "unit" to circuit.unit)
                link(device, "parameter", "$device/$param")
            }
        }
        for (file in files) {
            vertex("file/${file.name}", "representation", file.name, "sha256" to file.blob.hash, "ir" to file.representation)
            link("top", "representedBy", "file/${file.name}")
        }
        val names = files.map { it.name }.toSet()
        for (transform in transforms.filter { it.output in names }) {
            transform.inputs.forEach { link("file/${transform.output}","derivedFrom","file/$it") }
        }
        if ("constraints.json" in names) link("truth","definedIn","file/constraints.json")
        if ("technology.json" in names) link("tech","definedIn","file/technology.json")
        return Graph(vertices, edges.toList())
    }
}
