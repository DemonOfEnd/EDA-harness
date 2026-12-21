package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.nio.file.Files

@Serializable
data class Corner(val id: String, val vdd: Double, val tempC: Int, val kpPercent: Int) {
    init {
        key(id)
        ensure(vdd in 1.0..5.0 && tempC in -55..125 && kpPercent in 50..150) { "Invalid model corner" }
    }
}

/** Fixed library, not foundry data. Process variation scales both transconductances. */
object LevelOne {
    val nominal = Corner("typical", 3.3, 27, 100)
    val slow = Corner("slow", 3.0, 85, 80)
    val fast = Corner("fast", 3.6, -20, 120)
    val corners = listOf(nominal, slow, fast)

    internal data class Sample(val key: String, val high: Boolean, val vector: Int, val output: String)
    internal data class Crossing(val key: String, val number: Int, val rising: Boolean, val output: Int)
    internal data class Deck(val source: String, val samples: List<Sample>, val changes: List<Crossing>,
                             val endNs: Int, val columns: List<String>, val inputs: Int,
                             val sequence: List<Int>, val vdd: Double)

    /** Only internally generated element numbers, node indices and validated numeric values enter SPICE. */
    internal fun deck(c: Circuit, gate: CellFunction, corner: Corner,
                      sequence: List<Int> = gate.truth().indices.map { it xor (it shr 1) } + 0): Deck {
        ensure(c.ports == gate.interfacePorts()) { "Incorrect transient interface" }
        val nodes = c.nets().withIndex().associate { it.value to "q${it.index}" } + mapOf("VDD" to "vdd", "GND" to "0")
        fun node(net: String) = nodes.getValue(net)
        ensure(sequence.size in 2..256 && sequence.first() == 0 && sequence.last() == 0 &&
            sequence.zipWithNext().all { (a,b) -> Integer.bitCount(a xor b) == 1 }) { "Invalid directed input walk" }
        val samples = mutableListOf<Sample>()
        val changes = mutableListOf<Crossing>()
        val endNs = sequence.size * 5
        val vdd = corner.vdd
        val columns = listOf("time") + (gate.inputs + gate.outputs).map { "v(${node(it)})" } + "i(vsrc)"
        val source = buildString {
            appendLine("* Engineering Harness educational CMOS 200nm/lambda | ${corner.id}")
            appendLine(".temp ${corner.tempC}")
            appendLine(".options reltol=0.0001 abstol=1p")
            val common = "gamma=0.4 phi=0.7 lambda=0.02 cgso=2e-10 cgdo=2e-10"
            appendLine(".model MN NMOS level=1 kp=${corner.kpPercent}u vto=0.65 $common")
            appendLine(".model MP PMOS level=1 kp=${corner.kpPercent / 2.0}u vto=-0.65 $common")
            appendLine("Vsrc vdd 0 $vdd")
            gate.inputs.forEachIndexed { column, port ->
                var voltage = 0.0
                append("Vi$column ${node(port)} 0 PWL(0 0")
                for (i in 1..sequence.lastIndex) {
                    val bit = (sequence[i] shr (gate.inputs.lastIndex - column)) and 1
                    val next = bit * vdd
                    if (next != voltage) append(" ${5*i}n $voltage ${5*i}.05n $next")
                    voltage = next
                }
                appendLine(")")
            }
            c.devices.forEachIndexed { i, mos ->
                val bulk = if (mos.type == Polarity.P) "vdd" else "0"
                appendLine("M$i ${node(mos.drain)} ${node(mos.gate)} ${node(mos.source)} $bulk M${mos.type} " +
                    "w=${mos.width*200}n l=${mos.length*200}n")
            }
            gate.outputs.forEachIndexed { i, port -> appendLine("C$i ${node(port)} 0 10f") }
            appendLine(".tran 2p ${endNs}n")
            sequence.forEachIndexed { i, vector ->
                gate.outputs.forEachIndexed { j, name ->
                    val high = gate.expected(vector)[j] == '1'
                    val sample = Sample("vo_${i}_$j", high, vector, name)
                    samples += sample
                    appendLine(".measure tran ${sample.key} FIND v(${node(name)}) AT=${5*i + 4}n")
                    if (i > 0 && gate.expected(sequence[i-1])[j] != gate.expected(vector)[j]) {
                        val change = Crossing("ts_${changes.size}", i, high, j)
                        changes += change
                        val direction = if (high) "RISE" else "FALL"
                        appendLine(".measure tran ${change.key} WHEN v(${node(name)})=${vdd/2} $direction=1 TD=${5*i}n")
                    }
                }
            }
            appendLine(".measure tran iavg AVG i(vsrc) FROM=5n TO=${endNs}n")
            appendLine(".control")
            appendLine("set measureprec=14")
            appendLine("set numdgt=16")
            appendLine("run")
            appendLine("set wr_vecnames")
            appendLine("set wr_singlescale")
            appendLine("wrdata trace.dat " + columns.drop(1).joinToString(" "))
            appendLine("quit")
            appendLine(".endc")
            appendLine(".end")
        }
        return Deck(source, samples, changes, endNs, columns, gate.inputs.size, sequence, vdd)
    }

    private val measurement = Regex("""(?m)^\s*((?:vo_\d+_\d+|ts_\d+|iavg))\s*=\s*(\S+)""")
    internal fun readings(log: String): Map<String,Double>? {
        val values = mutableMapOf<String, Double>()
        for (m in measurement.findAll(log)) {
            val value = m.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
            if (values.put(m.groupValues[1], value) != null) return null
        }
        return values
    }

    internal data class Result(val status: Outcome, val message: String, val values: Map<String, Quantity> = emptyMap())

    internal fun analyze(log: String, complete: Boolean, deck: Deck, corner: Corner): Result {
        fun error(reason: String) = Result(Outcome.ERROR, reason)
        if (!complete || !Regex("""(?m)^ngspice-[^\n]+ done\s*$""").containsMatchIn(log) ||
            "Measurements for Transient Analysis" !in log || "simulation(s) aborted" in log) {
            return error("Incomplete transient analysis or waveform")
        }
        val values = readings(log) ?: return error("Invalid or repeated measurement")
        var worstMargin = Double.POSITIVE_INFINITY
        for (s in deck.samples) {
            val value = values[s.key] ?: return error("Missing output sample ${s.key}")
            val margin = if (s.high) value - corner.vdd * .8 else corner.vdd * .2 - value
            if (margin < 0 || value !in (-.1*corner.vdd)..(corner.vdd*1.1)) {
                return Result(Outcome.FAIL, "Vector ${s.vector} ${s.output}=$value V, expected ${if (s.high) "high" else "low"}")
            }
            worstMargin = minOf(worstMargin, margin)
        }
        val delays = deck.changes.map { change ->
            val crossing = values[change.key] ?: return error("Missing transition ${change.key}")
            val delay = crossing * 1e12 - (change.number * 5000 + 25)
            if (delay !in 0.0..3975.0) return Result(Outcome.FAIL, "Transition outside stimulus window ${change.key}")
            change.rising to delay
        }
        val rise = delays.filter { it.first }.maxOfOrNull { it.second } ?: return error("No measured rise")
        val fall = delays.filterNot { it.first }.maxOfOrNull { it.second } ?: return error("No measured fall")
        val current = values["iavg"] ?: return error("No supply current")
        val power = -corner.vdd * current * 1e6
        if (power <= 0.0 || !power.isFinite()) return error("Invalid average supply power")
        return Result(Outcome.PASS, "${deck.samples.size} voltage samples, ${delays.size} threshold crossings",
            mapOf("delay" to Quantity(maxOf(rise, fall), "ps"), "riseDelay" to Quantity(rise, "ps"),
                "fallDelay" to Quantity(fall, "ps"), "averagePower" to Quantity(power, "uW"),
                "sampleMargin" to Quantity(worstMargin, "V")))
    }
}

class Analog(private val repo: Repository, private val runner: ProcessRunner, private val token: Cancellation) {
    fun check(circuit: Circuit, gate: CellFunction, acrossCorners: Boolean, typical: Check? = null): Check {
        val name = if (acrossCorners) "pvt" else "transient"
        val engine = runner.tools.find("ngspice") ?: fail(Code.UNSUPPORTED, "ngspice not installed")
        val version = repo.workspace.transient { runner.version("ngspice", listOf("-v"), token, it) }
        val files = mutableListOf<Artifact>()
        val corners = if (acrossCorners) LevelOne.corners else listOf(LevelOne.nominal)
        val results = linkedMapOf<String, LevelOne.Result>()
        for (corner in corners) {
            token.check()
            val id = corner.id
            val deck = LevelOne.deck(circuit, gate, corner)
            if (acrossCorners && corner == LevelOne.nominal && typical?.name == "transient" &&
                typical.status == Outcome.PASS && typical.version == version &&
                typical.configuration["traceContract"] == JsonPrimitive(TransientTrace.VERSION)) {
                files += typical.artifacts
                results[id] = TransientTrace.replay(repo.cas, files, id, deck, corner, token)
                continue
            }
            val result = repo.workspace.transient { dir ->
                val source = dir.resolve("stimulus.cir")
                val trace = dir.resolve("trace.dat")
                Files.writeString(source, deck.source)
                files += Artifact("$id.cir", repo.cas.put(deck.source), "text/plain", "experiment")
                val run = runner.run(engine, listOf("-n","-b","stimulus.cir"), dir, Resources(1,256,64,2), token)
                TransientTrace.record(repo.cas, files, id, deck, corner, token, run, trace)
            }
            results[id] = result
        }
        val findings = results.filterValues { it.status != Outcome.PASS }.map { (id, result) ->
            Diagnostic("TRANSIENT_${result.status}", "$id ${result.message}", Severity.ERROR)
        }
        val status = when {
            results.values.any { it.status == Outcome.ERROR } -> Outcome.ERROR
            findings.isNotEmpty() -> Outcome.FAIL
            else -> Outcome.PASS
        }
        val values = sortedMapOf<String, Quantity>()
        for ((id, r) in results) for ((metric, value) in r.values) values[if (acrossCorners) "$id.$metric" else metric] = value
        if (acrossCorners && status == Outcome.PASS) {
            for (metric in listOf("delay","averagePower")) values[metric] = results.values.maxOf { it.values.getValue(metric).value }
                .let { Quantity(it, results.values.first().values.getValue(metric).unit) }
        }
        return Check(name, status, "ngspice", version, buildJsonObject {
            put("corners", Canonical.codec.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Corner.serializer()), corners))
            put("traceContract", TransientTrace.VERSION)
            put("technology", "educational-mocmos/9.08-level1-v1")
            put("inputs", "cyclic reflected Gray code, 5 ns per vector, 50 ps slew")
            put("delay", "maximum observed 50% to 50% delay, not all arcs")
            put("power", "mean supply power after initial settling")
            put("loadFf", 10)
            put("maxStepPs", 2)
            put("lowFraction", .2)
            put("highFraction", .8)
            put("timeoutSeconds", runner.governor.limits.processSeconds)
        }, findings, files, values, results.entries.joinToString(", ") { "${it.key} ${it.value.message}" })
    }
}
