package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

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
    internal data class Crossing(val key: String, val number: Int, val rising: Boolean)
    internal data class Deck(val source: String, val samples: List<Sample>, val changes: List<Crossing>,
                             val endNs: Int, val columns: Int)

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
                        val change = Crossing("ts_${changes.size}", i, high)
                        changes += change
                        val direction = if (high) "RISE" else "FALL"
                        appendLine(".measure tran ${change.key} WHEN v(${node(name)})=${vdd/2} $direction=1 TD=${5*i}n")
                    }
                }
            }
            appendLine(".measure tran iavg AVG i(vsrc) FROM=5n TO=${endNs}n")
            appendLine(".control")
            appendLine("run")
            appendLine("set wr_vecnames")
            appendLine("set wr_singlescale")
            appendLine("wrdata trace.dat " + (gate.inputs + gate.outputs).joinToString(" ") { "v(${node(it)})" } + " i(vsrc)")
            appendLine("quit")
            appendLine(".endc")
            appendLine(".end")
        }
        return Deck(source, samples, changes, endNs, 2 + gate.inputs.size + gate.outputs.size)
    }

    private val measurement = Regex("""(?m)^\s*((?:vo_\d+_\d+|ts_\d+|iavg))\s*=\s*(\S+)""")
    private val rowPattern = Regex("""No\. of Data Rows\s*:\s*(\d+)""")

    /** Require positive evidence in the transient report and the independent tabular output. */
    internal fun traceComplete(log: String, trace: Path, deck: Deck): Boolean {
        val expected = rowPattern.findAll(log).singleOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: return false
        if (expected !in 100..500000 || !Files.isRegularFile(trace) || Files.size(trace) !in 128L..(48 * MIB)) return false
        var rows = 0
        var time = -1.0
        Files.newBufferedReader(trace).use { r ->
            val separator = Regex("\\s+")
            val header = r.readLine()?.trim()?.split(separator) ?: return false
            if (header.size != deck.columns || header.first() != "time" || header.last() != "i(vsrc)") return false
            while (true) {
                val line = r.readLine() ?: break
                val values = line.trim().split(separator)
                if (values.size != deck.columns || values.any { it.toDoubleOrNull()?.isFinite() != true }) return false
                val next = values[0].toDouble()
                if (next < time || (rows == 0 && next != 0.0)) return false
                time = next
                rows++
            }
        }
        return rows == expected && abs(time - deck.endNs * 1e-9) < 1e-15
    }

    internal data class Result(val status: Outcome, val message: String, val values: Map<String, Quantity> = emptyMap())

    internal fun analyze(log: String, complete: Boolean, deck: Deck, corner: Corner): Result {
        fun error(reason: String) = Result(Outcome.ERROR, reason)
        if (!complete || !Regex("""(?m)^ngspice-[^\n]+ done\s*$""").containsMatchIn(log) ||
            "Measurements for Transient Analysis" !in log || "simulation(s) aborted" in log) {
            return error("Incomplete transient analysis or waveform")
        }
        val values = mutableMapOf<String, Double>()
        for (m in measurement.findAll(log)) {
            val value = m.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return error("Invalid measurement")
            if (values.put(m.groupValues[1], value) != null) return error("Repeated measurement")
        }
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
            if (corner == LevelOne.nominal && typical != null && typical.status == Outcome.PASS && typical.version == version) {
                files += typical.artifacts
                results[id] = LevelOne.Result(typical.status, typical.observation, typical.measurements)
                continue
            }
            val deck = LevelOne.deck(circuit, gate, corner)
            val result = repo.workspace.transient { dir ->
                val source = dir.resolve("stimulus.cir")
                val trace = dir.resolve("trace.dat")
                Files.writeString(source, deck.source)
                files += Artifact("$id.cir", repo.cas.put(deck.source), "text/plain", "experiment")
                val run = runner.run(engine, listOf("-n","-b","stimulus.cir"), dir, Resources(1,256,64,2), token)
                files += Artifact("$id.log", repo.cas.put(run.log), "text/plain", "evidence")
                if (Files.isRegularFile(trace)) files += Artifact("$id.dat", repo.cas.put(trace), "text/plain", "waveform")
                LevelOne.analyze(run.log, run.exit == 0 && LevelOne.traceComplete(run.log, trace, deck), deck, corner)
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
