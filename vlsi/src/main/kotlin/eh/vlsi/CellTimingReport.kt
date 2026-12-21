package eh.vlsi

import kotlin.math.abs

/** Parse the ordered report of the generated single-cell OpenSTA experiment (units are ns). */
internal object CellTimingReport {
    const val VERSION = "opensta-scalar-paths-v1"
    private val spaces = Regex("""\s+""")
    private val time = Regex("""-?\d+\.\d{6}""")
    private val directions = setOf("^", "v")
    private val corners = LevelOne.corners.map { it.id }.toSet()

    private fun agrees(value: String, expected: Double) =
        time.matches(value) && abs(value.toDouble() - expected) <= 1.1e-6

    fun slack(log: String, records: List<Transition>): Double? {
        if (records.isEmpty() || records.any { !it.delayPs.isFinite() || it.delayPs <= 0 ||
                !it.slewPs.isFinite() || it.slewPs <= 0 }) return null
        val lines = log.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.all { c -> c == '-' } }
            .map { it.replace(spaces, " ") }.iterator()
        fun line() = if (lines.hasNext()) lines.next() else ""
        fun step(label: String, delta: Double, stamp: Double): Boolean {
            val row = line().split(' ', limit = 3)
            return row.size == 3 && row[2] == label && agrees(row[0], delta) && agrees(row[1], stamp)
        }
        fun signal(label: String, delta: Double, stamp: Double): String? {
            val row = line().split(' ', limit = 4)
            if (row.size != 4 || row[3] != label || row[2] !in directions ||
                !agrees(row[0], delta) || !agrees(row[1], stamp)) return null
            return row[2]
        }
        fun total(label: String, value: Double): Boolean {
            val row = line().split(' ', limit = 2)
            return row.size == 2 && row[1] == label && agrees(row[0], value)
        }
        var minimum = Double.POSITIVE_INFINITY
        for ((pair, arcs) in records.groupBy { it.input to it.output }) {
            val (input, output) = pair
            if (line() != "Startpoint: $input (input port clocked by reference)" ||
                line() != "Endpoint: $output (output port clocked by reference)" ||
                line() != "Path Group: reference" || line() != "Path Type: max" || line() != "Delay Time Description")
                return null
            for (rise in listOf(false, true)) {
                if (arcs.filter { it.outputRises == rise }.map { it.corner }.toSet() != corners) return null
            }
            // The one scalar Liberty entry per output polarity is the worst over all sensitizing vectors.
            val delay = arcs.maxOf { it.delayPs } / 1000
            val arrival = .1 + delay
            if (!step("clock reference (rise edge)", .0, .0) || !step("clock network delay (ideal)", .0, .0)) return null
            val from = signal("input external delay", .1, .1) ?: return null
            if (signal("$input (in)", .0, .1) != from) return null
            val to = signal("cell0/$output (EH_MEASURED)", delay, arrival) ?: return null
            if (signal("$output (out)", .0, arrival) != to ||
                arcs.none { it.inputRises == (from == "^") && it.outputRises == (to == "^") } ||
                arcs.none { it.outputRises == (to == "^") && abs(it.delayPs / 1000 - delay) <= 1.1e-6 })
                return null
            val slack = .9 - arrival
            val verdict = if (slack < 0) "VIOLATED" else "MET"
            if (!total("data arrival time", arrival) ||
                !step("clock reference (rise edge)", 1.0, 1.0) ||
                !step("clock network delay (ideal)", .0, 1.0) ||
                !step("clock reconvergence pessimism", .0, 1.0) ||
                !step("output external delay", -.1, .9) ||
                !total("data required time", .9) || !total("data required time", .9) ||
                !total("data arrival time", -arrival) || !total("slack ($verdict)", slack)) return null
            minimum = minOf(minimum, slack)
        }
        val summary = line()
        if (!summary.startsWith("worst slack max ")) return null
        val value = summary.removePrefix("worst slack max ")
        if (!agrees(value, minimum) || line() != "EH_STA_DONE" || lines.hasNext()) return null
        return value.toDouble().takeIf { (it < 0) == (minimum < 0) }
    }
}
