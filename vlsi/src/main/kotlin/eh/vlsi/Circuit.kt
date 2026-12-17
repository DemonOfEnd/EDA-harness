package eh.vlsi

import eh.kernel.*
import kotlinx.serialization.Serializable
import java.util.Locale

private val IDENTIFIER = Regex("[A-Za-z][A-Za-z0-9_]{0,47}")
fun signal(name: String) = name.also { ensure(IDENTIFIER.matches(it)) { "Invalid scalar circuit identifier" } }

@Serializable
enum class Polarity { N, P }

@Serializable
enum class Port { IN, OUT, PWR, GND }

@Serializable
data class Mos(val id: String, val type: Polarity, val gate: String, val source: String, val drain: String,
               val width: Int, val length: Int) {
    init {
        listOf(id, gate, source, drain).forEach(::signal)
        ensure(width in 1..10000 && length in 1..10000) { "MOS width and length must be 1..10000 lambda" }
        ensure(source != drain) { "Shorted MOS source and drain" }
    }
}

@Serializable
data class Circuit(val name: String, val ports: Map<String, Port>, val devices: List<Mos>, val unit: String = "lambda") {
    init {
        signal(name)
        ensure(unit == "lambda") { "Circuit geometry must be integral lambda" }
        ports.keys.forEach(::signal)
        ensure(ports["VDD"] == Port.PWR && ports["GND"] == Port.GND && ports.size in 4..20 &&
            ports.values.count { it == Port.PWR || it == Port.GND } == 2 &&
            Port.IN in ports.values && Port.OUT in ports.values) { "Invalid CMOS interface" }
        ensure(devices.size in 1..512 && devices.distinctBy { it.id.uppercase(Locale.ROOT) }.size == devices.size) {
            "Circuit needs 1..512 unique MOS devices"
        }
        val nets = nets()
        ensure(nets.map { it.uppercase(Locale.ROOT) }.distinct().size == nets.size && nets.containsAll(ports.keys)) {
            "Unconnected export or case-insensitive alias"
        }
    }

    fun nets() = devices.flatMap { listOf(it.gate, it.source, it.drain) }.toSortedSet()
    fun normalized() = copy(ports = ports.toSortedMap(), devices = devices.sortedBy { it.id })

    fun tsv(): String = buildString {
        append("cell\t$name\n")
        for (m in devices.sortedBy { it.id }) append("mos\t${m.id}\t${m.type}\t${m.gate}\t${m.source}\t${m.drain}\t${m.width}\t${m.length}\n")
        for ((n, p) in ports.toSortedMap()) append("port\t$n\t$p\n")
    }

    companion object {
        fun parse(text: String): Circuit {
            val rows = text.lineSequence().filter { it.isNotBlank() }.map { it.split('\t') }.toList()
            ensure(rows.size in 3..540 && rows.first().size == 2 && rows.first()[0] == "cell") { "Invalid cell header" }
            val ports = sortedMapOf<String, Port>()
            val devices = mutableListOf<Mos>()
            for (r in rows.drop(1)) {
                when {
                    r[0] == "port" && r.size == 3 -> ensure(ports.put(r[1], Port.valueOf(r[2])) == null) { "Duplicate export" }
                    r[0] == "mos" && r.size == 8 -> devices += Mos(r[1], Polarity.valueOf(r[2]), r[3], r[4], r[5], r[6].toInt(), r[7].toInt())
                    else -> fail(Code.INVALID_INPUT, "Unknown circuit record")
                }
            }
            return Circuit(rows[0][1], ports, devices).normalized()
        }
    }
}

@Serializable
enum class Gate(val inputs: List<String>, val outputs: List<String> = listOf("Y")) {
    INV(listOf("A")), BUFFER(listOf("A")),
    NAND2(listOf("A", "B")), NOR2(listOf("A", "B")),
    AND2(listOf("A", "B")), OR2(listOf("A", "B")),
    XOR2(listOf("A", "B")), XNOR2(listOf("A", "B")),
    MUX2(listOf("A", "B", "S")),
    HALF_ADDER(listOf("A", "B"), listOf("SUM", "COUT")),
    FULL_ADDER(listOf("A", "B", "CIN"), listOf("SUM", "COUT"));

    /** Oracle uses arithmetic and truth functions, independent of topology and workers. */
    fun expected(index: Int): String {
        ensure(index in 0 until (1 shl inputs.size)) { "Input outside truth table" }
        val bits = inputs.indices.map { index shr (inputs.lastIndex - it) and 1 }
        val a = bits.first()
        val b = bits.getOrNull(1) ?: 0
        val s = bits.getOrNull(2) ?: 0
        return when (this) {
            INV -> 1 - a
            BUFFER -> a
            AND2 -> a and b
            OR2 -> a or b
            NAND2 -> 1 - (a and b)
            NOR2 -> 1 - (a or b)
            XOR2 -> a xor b
            XNOR2 -> 1 - (a xor b)
            MUX2 -> if (s == 0) a else b
            HALF_ADDER, FULL_ADDER -> return "${(a + b + s) % 2}${(a + b + s) / 2}"
        }.toString()
    }

    fun interfacePorts() = inputs.associateWith { Port.IN } + outputs.associateWith { Port.OUT } +
        mapOf("VDD" to Port.PWR, "GND" to Port.GND)

    fun truth(): List<String> = (0 until (1 shl inputs.size)).map(::expected)
}

@Serializable
enum class Topology { STATIC, NAND, NOR }

@Serializable
data class Intent(
    val name: String, val gate: Gate,
    val nWidth: Int = 3, val pWidth: Int = 6, val length: Int = 2,
    val topology: Topology = Topology.STATIC,
    val schema: Int = SCHEMA,
    val hierarchical: Boolean = false
) {
    init {
        signal(name)
        ensure(schema == SCHEMA && nWidth in 1..10000 && pWidth in 1..10000 && length in 1..10000) { "Invalid design dimensions" }
        ensure(topology == Topology.STATIC || gate in setOf(Gate.XOR2, Gate.XNOR2, Gate.HALF_ADDER, Gate.FULL_ADDER)) {
            "Alternative topologies apply to XOR, XNOR and adder cells"
        }
    }
    fun build(): Circuit = if (hierarchical) Hierarchy.from(this).flatten() else CmosBuilder(this).build()
}

/** Pull networks have explicit intermediate nets. Source points toward the corresponding rail. */
private class CmosBuilder(private val spec: Intent) {
    private val devices = mutableListOf<Mos>()
    private var fresh = 0
    private fun net() = "T${fresh++}"
    private var n = 0
    private var p = 0
    private fun nmos(g: String, source: String, drain: String) {
        devices += Mos("MN${n++}", Polarity.N, g, source, drain, spec.nWidth, spec.length)
    }
    private fun pmos(g: String, source: String, drain: String) {
        devices += Mos("MP${p++}", Polarity.P, g, source, drain, spec.pWidth, spec.length)
    }
    private fun inv(a: String, y: String = net()): String {
        nmos(a, "GND", y)
        pmos(a, "VDD", y)
        return y
    }
    private fun nand(a: String, b: String, y: String = net()): String {
        val x = net()
        nmos(a, "GND", x)
        nmos(b, x, y)
        pmos(a, "VDD", y)
        pmos(b, "VDD", y)
        return y
    }
    private fun nor(a: String, b: String, y: String = net()): String {
        val x = net()
        nmos(a, "GND", y)
        nmos(b, "GND", y)
        pmos(a, "VDD", x)
        pmos(b, x, y)
        return y
    }
    private fun xor(a: String, b: String, y: String = net()): String {
        when (spec.topology) {
            Topology.NAND -> {
                val ab = nand(a, b)
                nand(nand(a, ab), nand(b, ab), y)
            }
            Topology.NOR -> {
                val ab = nor(a, b)
                inv(nor(nor(a, ab), nor(b, ab)), y)
            }
            Topology.STATIC -> {
                val na = inv(a)
                val nb = inv(b)
                val x = net()
                val u = net()
                val v = net()
                nmos(a, "GND", u)
                nmos(b, u, y)
                nmos(na, "GND", v)
                nmos(nb, v, y)
                pmos(a, "VDD", x)
                pmos(b, "VDD", x)
                pmos(na, x, y)
                pmos(nb, x, y)
            }
        }
        return y
    }
    fun build(): Circuit {
        when (spec.gate) {
            Gate.INV -> inv("A", "Y")
            Gate.BUFFER -> inv(inv("A"), "Y")
            Gate.NAND2 -> nand("A", "B", "Y")
            Gate.NOR2 -> nor("A", "B", "Y")
            Gate.AND2 -> inv(nand("A", "B"), "Y")
            Gate.OR2 -> inv(nor("A", "B"), "Y")
            Gate.XOR2 -> xor("A", "B", "Y")
            Gate.XNOR2 -> inv(xor("A", "B"), "Y")
            Gate.MUX2 -> nand(nand("A", inv("S")), nand("B", "S"), "Y")
            Gate.HALF_ADDER -> {
                xor("A", "B", "SUM")
                inv(nand("A", "B"), "COUT")
            }
            Gate.FULL_ADDER -> {
                val parity = xor("A", "B")
                xor(parity, "CIN", "SUM")
                nand(nand("A", "B"), nand(parity, "CIN"), "COUT")
            }
        }
        return Circuit(spec.name, spec.gate.interfacePorts(), devices).normalized()
    }
}
