package eh.vlsi

import eh.kernel.*
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
data class CellUse(val id: String, val prototype: String, val pins: Map<String,String>) {
    init { signal(id); signal(prototype); pins.forEach { (pin,net) -> signal(pin); signal(net) } }
    fun net(local: String) = pins[local] ?: signal("${id}_$local")
    fun device(local: String) = signal("${id}_$local")
}

/** A root schematic over reusable MOS leaves. Internal nets and transistors are local to an instance. */
@Serializable
data class Hierarchy(val root: String, val exports: Map<String,Port>, val uses: List<CellUse>, val leaves: List<Circuit>) {
    init {
        signal(root)
        ensure(uses.size in 1..64 && leaves.size in 1..16 && exports.size in 4..20) { "Hierarchy size outside supported bounds" }
        val definitions = leaves.associateBy { it.name }
        val names = listOf(root) + leaves.map { it.name }
        ensure(names.distinctBy { it.uppercase(Locale.ROOT) }.size == names.size &&
            uses.distinctBy { it.id.uppercase(Locale.ROOT) }.size == uses.size &&
            definitions.keys == uses.map { it.prototype }.toSet()) { "Aliased, unresolved or unused hierarchy name" }
        ensure(uses.sumOf { definitions.getValue(it.prototype).devices.size } <= 512) { "Too many expanded MOS devices" }
        val nets = uses.flatMap { it.pins.values }.toSet()
        val internal = mutableSetOf<String>()
        val drivers = mutableMapOf<String,String>()
        val loads = mutableSetOf<String>()
        for (u in uses) {
            val leaf = definitions.getValue(u.prototype)
            ensure(u.pins.keys == leaf.ports.keys && u.pins["VDD"] == "VDD" && u.pins["GND"] == "GND") {
                "Hierarchy pin set or supply binding disagrees with the leaf"
            }
            for (wire in leaf.nets() - leaf.ports.keys) {
                val expanded = u.net(wire)
                ensure(expanded !in nets && internal.add(expanded)) { "Ambiguous private network in flattened circuit" }
            }
            for ((pin,type) in leaf.ports) {
                val net = u.pins.getValue(pin)
                when (type) {
                    Port.OUT -> ensure(drivers.put(net,u.id) == null && (net !in exports || exports[net] == Port.OUT)) {
                        "Multiple or conflicting drivers in hierarchy"
                    }
                    Port.IN -> loads += net
                    else -> ensure(exports[net] == type) { "Invalid rail in hierarchy" }
                }
            }
        }
        ensure(nets.containsAll(exports.keys) && exports.filterValues { it == Port.OUT }.keys.all { it in drivers } &&
            loads.all { it in drivers || exports[it] == Port.IN } && drivers.keys.all { it in loads || exports[it] == Port.OUT }) {
            "Unconnected hierarchy port or undriven interconnect"
        }
        val waiting = uses.associate { u ->
            u.id to definitions.getValue(u.prototype).ports.filterValues { it == Port.IN }.keys
                .mapNotNull { drivers[u.pins.getValue(it)] }.toMutableSet()
        }.toMutableMap()
        while (waiting.isNotEmpty()) {
            val clear = waiting.filterValues { it.isEmpty() }.keys
            ensure(clear.isNotEmpty()) { "Combinational hierarchy cycle" }
            clear.forEach(waiting::remove)
            waiting.values.forEach { it.removeAll(clear) }
        }
    }

    fun flatten(): Circuit {
        val byName = leaves.associateBy { it.name }
        val expanded = uses.flatMap { u ->
            byName.getValue(u.prototype).devices.map { m ->
                m.copy(id=u.device(m.id),gate=u.net(m.gate),source=u.net(m.source),drain=u.net(m.drain))
            }
        }
        return Circuit(root,exports,expanded).normalized()
    }

    /** An edit must preserve the identity of every shared leaf. No implicit cloning or rewiring. */
    fun withDimensions(circuit: Circuit): Hierarchy {
        val requested = circuit.devices.associateBy { it.id }
        val updated = leaves.map { leaf ->
            val owners = uses.filter { it.prototype == leaf.name }
            leaf.copy(devices=leaf.devices.map { m ->
                val sizes = owners.map { u ->
                    val target = requested[u.device(m.id)] ?: fail(Code.POLICY,"Missing hierarchical device")
                    target.width to target.length
                }.distinct()
                ensure(sizes.size == 1,Code.POLICY) { "A shared device requires identical dimensions in every instance" }
                m.copy(width=sizes.single().first,length=sizes.single().second)
            })
        }
        return copy(leaves=updated).also {
            ensure(it.flatten() == circuit,Code.POLICY) { "This edit cannot preserve the native hierarchy" }
        }
    }

    fun tsv(): String = buildString {
        append("root\t$root\n")
        for ((key,type) in exports.toSortedMap()) append("export\t$key\t$type\n")
        for (u in uses.sortedBy { it.id }) {
            append("inst\t${u.id}\t${u.prototype}\n")
            for ((pin,net) in u.pins.toSortedMap()) append("bind\t${u.id}\t$pin\t$net\n")
        }
        for (leaf in leaves.sortedBy { it.name }) append(leaf.tsv()).append("end\n")
    }

    companion object {
        fun parse(source: String): Hierarchy {
            val lines = source.trimEnd().lines()
            ensure(lines.size in 5..8192 && lines.first().startsWith("root\t")) { "Invalid hierarchy" }
            val exports = sortedMapOf<String,Port>()
            val uses = mutableListOf<CellUse>()
            val leaves = mutableListOf<Circuit>()
            var i = 1
            while (i < lines.size) {
                val row = lines[i].split('\t')
                when (row.first()) {
                    "export" -> {
                        ensure(row.size == 3 && exports.put(row[1],Port.valueOf(row[2])) == null) { "Invalid root export" }
                        i++
                    }
                    "inst" -> {
                        ensure(row.size == 3) { "Invalid instance" }
                        i++
                        val pins = sortedMapOf<String,String>()
                        while (i < lines.size && lines[i].startsWith("bind\t")) {
                            val pin = lines[i++].split('\t')
                            ensure(pin.size == 4 && pin[1] == row[1] && pins.put(pin[2],pin[3]) == null) { "Invalid port binding" }
                        }
                        uses += CellUse(row[1],row[2],pins)
                    }
                    "cell" -> {
                        val start = i
                        while (i < lines.size && lines[i] != "end") i++
                        ensure(i < lines.size) { "Truncated leaf" }
                        leaves += Circuit.parse(lines.subList(start,i++).joinToString("\n"))
                    }
                    else -> fail(Code.INVALID_INPUT,"Unexpected hierarchy instruction")
                }
            }
            return Hierarchy(lines.first().substringAfter('\t'),exports,uses,leaves).also {
                ensure(it.tsv() == source,Code.INTEGRITY) { "Noncanonical hierarchy report" }
            }
        }

        fun from(intent: Intent): Hierarchy {
            val uses = mutableListOf<CellUse>()
            val leaves = sortedMapOf<String,Circuit>()
            fun block(gate: Gate, a: String, b: String? = null, y: String = "T${uses.size}"): String {
                val name = "EH_${gate.name}"
                ensure(!name.equals(intent.name,ignoreCase=true)) { "Root collides with reserved leaf $name" }
                val topology = if (gate == Gate.XOR2) intent.topology else Topology.STATIC
                leaves.getOrPut(name) { intent.copy(name=name,gate=gate,topology=topology,hierarchical=false).build() }
                val pins = sortedMapOf("A" to a,"Y" to y,"GND" to "GND","VDD" to "VDD")
                if (b != null) pins["B"] = b
                uses += CellUse("U${uses.size}",name,pins)
                return y
            }
            when (intent.gate) {
                is FunctionTable -> {
                    val mapping = TableSynthesis.map(intent.gate,intent.topology)
                    ensure(mapping.steps.size <= 64,Code.UNSUPPORTED) { "Mapping exceeds the 64 instance hierarchy profile" }
                    for ((kind,a,b,y) in mapping.steps) block(kind,a,b,y)
                }
                Gate.BUFFER -> block(Gate.INV,block(Gate.INV,"A"),y="Y")
                Gate.AND2 -> block(Gate.INV,block(Gate.NAND2,"A","B"),y="Y")
                Gate.OR2 -> block(Gate.INV,block(Gate.NOR2,"A","B"),y="Y")
                Gate.XNOR2 -> block(Gate.INV,block(Gate.XOR2,"A","B"),y="Y")
                Gate.MUX2 -> {
                    val low = block(Gate.NAND2,"A",block(Gate.INV,"S"))
                    val high = block(Gate.NAND2,"B","S")
                    block(Gate.NAND2,low,high,"Y")
                }
                Gate.HALF_ADDER -> {
                    block(Gate.XOR2,"A","B","SUM")
                    block(Gate.AND2,"A","B","COUT")
                }
                Gate.FULL_ADDER -> {
                    val parity = block(Gate.XOR2,"A","B")
                    block(Gate.XOR2,parity,"CIN","SUM")
                    val carryAB = block(Gate.NAND2,"A","B")
                    val carryIn = block(Gate.NAND2,parity,"CIN")
                    block(Gate.NAND2,carryAB,carryIn,"COUT")
                }
                Gate.INV -> block(Gate.INV,"A",y="Y")
                Gate.NAND2,Gate.NOR2,Gate.XOR2 -> block(intent.gate as Gate,"A","B","Y")
            }
            return Hierarchy(intent.name,intent.gate.interfacePorts(),uses,leaves.values.toList())
        }
    }
}
