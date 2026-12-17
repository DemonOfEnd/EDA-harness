package eh.harness

import eh.kernel.*
import java.math.BigInteger

internal data class TraceResult(val status: Outcome, val message: String)

/** Verify positive completion, exact coverage, reference outputs and an independent VCD time series. */
internal object RtlTrace {
    private val sample = Regex("EH_SAMPLE (0|[1-9][0-9]{0,4}) ([a-f0-9xz]{64})")
    private val definition = Regex("\\\$var\\s+wire\\s+256\\s+(\\S+)\\s+observed\\s+\\[255:0]\\s+\\\$end")
    private val value = Regex("b([01xz]{1,256}) (\\S+)")

    fun verify(expected: List<String>, log: String, wave: String): TraceResult {
        fun error(reason: String) = TraceResult(Outcome.ERROR,reason)
        if (expected.isEmpty() || expected.size > 4096 || expected.any { !it.matches(Regex("[0-9a-f]{64}")) }) {
            return error("Invalid reference trace")
        }
        val events = log.lineSequence().filter { it.startsWith("EH_") }.toList()
        if (events.size != expected.size+1 || events.last() != "EH_COMPLETE ${expected.size}") {
            return error("Missing completion or unexpected sample count")
        }
        val outputs = mutableListOf<String>()
        for (i in expected.indices) {
            val m = sample.matchEntire(events[i]) ?: return error("Malformed sample $i")
            if (m.groupValues[1] != i.toString()) return error("Out-of-order cycle $i")
            outputs += m.groupValues[2]
        }
        val firstMismatch = expected.indices.firstOrNull { outputs[it] != expected[it] }
        val id = wave.lineSequence().mapNotNull { definition.matchEntire(it)?.groupValues?.get(1) }.singleOrNull()
            ?: return error("Missing or repeated VCD output signal")
        if (!wave.contains("\$timescale\n\t1ps\n\$end") || !wave.contains("\$enddefinitions \$end")) {
            return error("Unexpected VCD header")
        }
        var time = -1L
        var cycle = 0
        var last: String? = null
        for (line in wave.lineSequence()) {
            if (line.startsWith("#")) {
                val next = line.substring(1).toLongOrNull() ?: return error("Invalid VCD time")
                if (next < time || next < 0) return error("Nonmonotonic VCD time")
                while (cycle < expected.size && 4000L + 10000L * cycle < next) {
                    if (last == null || last != outputs[cycle]) return error("VCD/log disagreement at cycle $cycle")
                    cycle++
                }
                time = next
            } else if (line.startsWith("b") && line.endsWith(" $id")) {
                val raw = value.matchEntire(line)?.groupValues?.get(1) ?: return error("Malformed VCD value")
                last = if ('x' in raw || 'z' in raw) {
                    if (firstMismatch != null) return TraceResult(Outcome.FAIL,"Unknown logic in trace with mismatch at $firstMismatch")
                    null
                } else BigInteger(raw,2).toString(16).padStart(64,'0')
            }
        }
        if (cycle != expected.size || time != 10000L * expected.size) return error("Incomplete VCD")
        return if (firstMismatch != null) TraceResult(Outcome.FAIL,"Reference mismatch at cycle $firstMismatch")
        else TraceResult(Outcome.PASS,"Matched all $cycle 256-bit samples and VCD timestamps against the independent oracle")
    }
}
