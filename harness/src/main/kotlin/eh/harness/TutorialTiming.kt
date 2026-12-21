package eh.harness

import kotlin.math.abs

/** Parse the single max-delay path of the bundled EHINV chain. All report values have six decimals. */
internal object TutorialTiming {
    const val VERSION = "eh-tutorial-path-1"
    data class Path(val slack: Double, val arrival: Double, val required: Double, val meetsBudget: Boolean)
    private val spaces = Regex("\\s+")
    private val decimal = Regex("""-?\d{1,3}\.\d{6}""")

    // Work in femtoseconds so a rounding allowance is exactly one printed unit.
    private fun fs(value: String): Int {
        require(decimal.matches(value))
        return value.replace(".","").toInt()
    }

    fun read(log: String, routed: Boolean): Path? = try {
        require(log.length <= 1_048_576 && "[ERROR" !in log && "Error:" !in log && "ERROR:" !in log)
        val rows = log.lineSequence().map { it.trim().replace(spaces," ") }
            .filter { it.isNotEmpty() && !it.all { c -> c == '-' } }.toList()
        val end = if (routed) "EH_ROUTE_COMPLETE" else "EH_STA_COMPLETE"
        require(rows.count { it.startsWith("Startpoint:") } == 1 && rows.count { it.startsWith("Endpoint:") } == 1 &&
            rows.count { it.startsWith("worst slack") } == 1 && rows.count { it.startsWith("EH_") } == 1 &&
            rows.count { "(EHINV)" in it } == 4 && rows.lastOrNull() == end)
        val path = rows.dropWhile { !it.startsWith("Startpoint:") }
        require(path.size == 25 && path.take(7) == listOf(
            "Startpoint: A (input port clocked by reference)", "Endpoint: Y (output port clocked by reference)",
            "Path Group: reference","Path Type: max","Delay Time Description",
            "0.000000 0.000000 clock reference (rise edge)","0.000000 0.000000 clock network delay (ideal)"))
        val edge = path[7].split(' ').getOrNull(2)
        require(edge == "^" || edge == "v")
        require(path[7] == "0.100000 0.100000 $edge input external delay" && path[8] == "0.000000 0.100000 $edge A (in)")
        var previous = 100000
        var model = true
        for (i in 0..4) {
            val parts = path[i+9].split(' ',limit=4)
            val direction = if (i%2 == 1 || i == 4) edge else if (edge == "^") "v" else "^"
            val target = if (i == 4) "Y (out)" else "x$i/Y (EHINV)"
            require(parts.size == 4 && parts[2] == direction && parts[3] == target)
            val delay = fs(parts[0])
            val total = fs(parts[1])
            require(delay >= 0 && total >= previous && abs(total-previous-delay) <= 1)
            val intrinsic = if (i == 4) 0 else if (direction == "^") 70000 else 72000
            val validDelay = if (routed) delay >= intrinsic-1 else delay == intrinsic
            if (!validDelay) model = false
            previous = total
        }
        require(path.subList(15,21) == listOf(
            "1.000000 1.000000 clock reference (rise edge)", "0.000000 1.000000 clock network delay (ideal)",
            "0.000000 1.000000 clock reconvergence pessimism", "-0.100000 0.900000 output external delay",
            "0.900000 data required time","0.900000 data required time"))
        fun reported(index: Int, suffix: String): Int {
            require(path[index].endsWith(" $suffix"))
            return fs(path[index].removeSuffix(" $suffix"))
        }
        val arrival = reported(14,"data arrival time")
        val required = reported(20,"data required time")
        require(arrival == previous && reported(21,"data arrival time") == -arrival)
        require(path[23].startsWith("worst slack max "))
        val slack = fs(path[23].removePrefix("worst slack max "))
        val verdict = if (slack >= 0) "MET" else "VIOLATED"
        require(reported(22,"slack ($verdict)") == slack && abs(required-arrival-slack) <= 1)
        val meets = model && if (routed) slack >= 0 else slack == 516000
        Path(slack/1e6,arrival/1e6,required/1e6,meets)
    } catch (_: IllegalArgumentException) {
        null
    }
}
