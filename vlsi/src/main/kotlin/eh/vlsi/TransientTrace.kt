package eh.vlsi

import eh.execution.Cancellation
import eh.execution.MIB
import eh.execution.ProcessResult
import eh.kernel.Artifact
import eh.kernel.Check
import eh.kernel.Outcome
import eh.kernel.Quantity
import kotlinx.serialization.json.JsonPrimitive
import eh.storage.Cas
import java.io.BufferedReader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.StringTokenizer
import kotlin.math.abs

/** Reconstruct the generated FIND, WHEN and AVG measurements from the persisted wrdata samples. */
internal object TransientTrace {
    const val VERSION = "ngspice-pwl-50ps-wrdata-v2"
    private val rowPattern = Regex("""No\. of Data Rows\s*:\s*(\d+)""")
    private val window = Regex("""(?m)^iavg\s*=\s*\S+\s+from=\s*(\S+)\s+to=\s*(\S+)\s*$""")
    private val whitespace = Regex("""\s+""")
    private const val MAX_TRACE = 48 * MIB
    private const val VOLTS = 1e-9
    private const val SECONDS = 1e-20

    fun record(cas: Cas, files: MutableList<Artifact>, id: String, deck: LevelOne.Deck, corner: Corner,
               token: Cancellation, run: ProcessResult, trace: Path): LevelOne.Result {
        files += Artifact("$id.log", cas.put(run.log), "text/plain", "evidence")
        if (Files.isRegularFile(trace, NOFOLLOW_LINKS) && Files.size(trace) in 128L..MAX_TRACE)
            files += Artifact("$id.dat", cas.put(trace), "text/plain", "waveform")
        if (run.exit != 0) return LevelOne.Result(Outcome.ERROR, "ngspice exit ${run.exit}")
        return replay(cas, files, id, deck, corner, token)
    }

    fun replay(cas: Cas, files: List<Artifact>, id: String, deck: LevelOne.Deck, corner: Corner,
               token: Cancellation): LevelOne.Result {
        fun blob(ext: String) = files.singleOrNull { it.name == "$id.$ext" }?.blob
        val source = blob("cir")
        val report = blob("log")
        val trace = blob("dat")
        if (source == null || report == null || trace == null || trace.bytes !in 128L..MAX_TRACE ||
            cas.text(source) != deck.source) return LevelOne.Result(Outcome.ERROR, "Missing or inconsistent ngspice artifacts")
        val log = cas.text(report)
        val valid = cas.read(trace) { matches(log, it.bufferedReader(), deck, token) }
        return LevelOne.analyze(log, valid, deck, corner)
    }

    /** Recheck a cache hit against the requested topology and sizing, including the individual corner values. */
    fun validPvt(cas: Cas, checks: List<Check>, circuit: Circuit, gate: CellFunction, token: Cancellation): Boolean {
        val nominal = checks.singleOrNull { it.name == "transient" } ?: return false
        val pvt = checks.singleOrNull { it.name == "pvt" } ?: return false
        if (listOf(nominal, pvt).any { it.status != Outcome.PASS || it.engine != "ngspice" ||
            it.configuration["traceContract"] != JsonPrimitive(VERSION) } || nominal.version != pvt.version ||
            nominal.artifacts != pvt.artifacts.filter { it.name.startsWith("typical.") }) return false
        val expected = mutableMapOf<String,Quantity>()
        for (corner in LevelOne.corners) {
            val deck = LevelOne.deck(circuit, gate, corner)
            val result = replay(cas, pvt.artifacts, corner.id, deck, corner, token)
            if (result.status != Outcome.PASS || (corner == LevelOne.nominal && result.values != nominal.measurements)) return false
            for ((metric, value) in result.values) {
                expected["${corner.id}.$metric"] = value
                if (metric in setOf("delay", "averagePower") && value.value > (expected[metric]?.value ?: -1.0))
                    expected[metric] = value
            }
        }
        return pvt.measurements == expected
    }

    fun matches(log: String, trace: BufferedReader, deck: LevelOne.Deck, token: Cancellation): Boolean {
        val expected = rowPattern.findAll(log).singleOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: return false
        if (expected !in 100..500000 || trace.readLine()?.trim()?.split(whitespace) != deck.columns) return false
        val interval = window.findAll(log).singleOrNull() ?: return false
        val start = interval.groupValues[1].toDoubleOrNull() ?: return false
        val end = interval.groupValues[2].toDoubleOrNull() ?: return false
        if (start != 5e-9 || !end.isFinite() || abs(end - deck.endNs*1e-9) > SECONDS) return false
        val readings = LevelOne.readings(log)?.toMutableMap() ?: return false
        val outputs = deck.columns.size - deck.inputs - 2
        val pending = Array(outputs * 2) { ArrayDeque<LevelOne.Crossing>() }
        for (c in deck.changes) pending[2 * c.output + (if (c.rising) 1 else 0)].addLast(c)
        var prev = DoubleArray(deck.columns.size)
        var next = DoubleArray(deck.columns.size)
        var sample = 0
        var charge = 0.0
        var span = 0.0
        val half = deck.vdd / 2
        repeat(expected) { row ->
            if (row % 2048 == 0) token.check()
            val line = trace.readLine() ?: return false
            if (line.length > 1024) return false
            val fields = StringTokenizer(line)
            if (fields.countTokens() != next.size) return false
            for (j in next.indices) {
                val value = fields.nextToken().toDoubleOrNull() ?: return false
                if (!value.isFinite()) return false
                next[j] = value
            }
            val time = next[0]
            val dt = time - prev[0]
            if (time > end + SECONDS || (row == 0 && time != 0.0) ||
                (row > 0 && (dt <= 0.0 || dt > 2e-12 + SECONDS))) return false
            if (!stimulus(next, deck)) return false
            if (row > 0) {
                // AVG uses trapezoids between points in the closed interval, without extrapolation.
                if (prev[0] >= 5e-9) {
                    charge += 0.5 * (next.last() + prev.last()) * dt
                    span += dt
                }
                val at = (sample * 5 + 4) * 1e-9
                for (j in 0 until outputs) {
                    val column = j + 1 + deck.inputs
                    val a = prev[column]
                    val b = next[column]
                    if (time >= at) {
                        val value = readings.remove(deck.samples[sample * outputs + j].key) ?: return false
                        val estimate = a + (b - a) * ((at - prev[0]) / dt)
                        if (!estimate.isFinite() || abs(estimate - value) > VOLTS) return false
                    }
                    val direction = when {
                        a < half && b >= half -> 1
                        a > half && b <= half -> 0
                        else -> continue
                    }
                    val crossing = prev[0] + dt * (half - a) / (b - a)
                    if (!crossing.isFinite()) return false
                    // A faulty circuit can satisfy several earlier WHEN requests on the same later edge.
                    val queue = pending[2*j + direction]
                    while (queue.isNotEmpty() && queue.first().number * 5e-9 <= crossing) {
                        val measured = readings.remove(queue.removeFirst().key) ?: return false
                        if (abs(measured - crossing) > SECONDS) return false
                    }
                }
                if (time >= at) sample++
            }
            val swap = prev
            prev = next
            next = swap
        }
        val mean = readings.remove("iavg") ?: return false
        return trace.readLine() == null && readings.isEmpty() && sample == deck.sequence.size &&
            abs(prev[0] - deck.endNs * 1e-9) <= SECONDS && span > 0 && charge.isFinite() &&
            abs(charge / span - mean) <= maxOf(1e-17, abs(mean) * 1e-10)
    }

    private fun stimulus(row: DoubleArray, deck: LevelOne.Deck): Boolean {
        val ps = row[0] * 1e12
        val index = (ps / 5000).toInt().coerceAtMost(deck.sequence.lastIndex)
        val from = deck.sequence[maxOf(0, index - 1)]
        val to = deck.sequence[index]
        val progress = ((ps - 5000 * index) / 50).coerceIn(0.0, 1.0)
        for (j in 1..deck.inputs) {
            val shift = deck.inputs - j
            val old = (from shr shift) and 1
            val new = (to shr shift) and 1
            if (abs(row[j] - deck.vdd * (old + progress * (new - old))) > VOLTS) return false
        }
        return true
    }
}
