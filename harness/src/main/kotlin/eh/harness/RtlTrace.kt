package eh.harness

import eh.kernel.Outcome

internal data class TraceResult(val status: Outcome, val message: String)

/** Only the trusted, zero-delay VLSI-Bench driver is supported. It samples before each rising edge. */
internal object RtlTrace {
    const val VERSION = "icarus-rtl-v2"
    private const val HALF_PERIOD = 5000
    private val sample = Regex("EH_SAMPLE (0|[1-9][0-9]{0,4}) ([a-f0-9xzXZ]{64})")
    private val input = Regex("[01] [0-9a-f]{32}")
    private val output = Regex("[0-9a-f]{64}")
    private val definition = Regex("\\\$var\\s+(wire|reg|integer)\\s+(\\d+)\\s+(\\S+)\\s+(\\w+)(?:\\s+\\[(\\d+):0])?\\s+\\\$end")
    private val vector = Regex("b([01xz]{1,256})\\s+(\\S+)")
    private val scalar = Regex("([01xz])(\\S+)")
    private val ports = mapOf("clk" to 1, "reset" to 1, "stimulus" to 128, "observed" to 256)

    private fun error(message: String) = TraceResult(Outcome.ERROR,message)

    fun verify(stimuli: List<String>, expected: List<String>, log: String, wave: String): TraceResult {
        if (expected.size !in 1..4096 || stimuli.size != expected.size || stimuli.any { !input.matches(it) } ||
            expected.any { !output.matches(it) }) return error("Invalid reference trace")
        val events = log.lineSequence().filter { it.startsWith("EH_") }.toList()
        if (events.size != expected.size+1 || events.last() != "EH_COMPLETE ${expected.size}") {
            return error("Missing completion or unexpected sample count")
        }
        val outputs = expected.indices.map { i ->
            val m = sample.matchEntire(events[i]) ?: return error("Malformed sample $i")
            if (m.groupValues[1] != i.toString()) return error("Out-of-order cycle $i")
            m.groupValues[2]
        }
        val lines = wave.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.iterator()
        val symbols = readHeader(lines) ?: return error("Invalid VCD testbench header")
        if (!matches(lines,symbols,stimuli,outputs)) return error("VCD clock, stimulus or output disagrees with the run")
        val mismatch = expected.indices.firstOrNull { outputs[it] != expected[it] }
        return if (mismatch != null) TraceResult(Outcome.FAIL,"Reference mismatch at cycle $mismatch")
        else TraceResult(Outcome.PASS,"Matched all ${expected.size} 256-bit samples, input vectors, reset and clock edges")
    }

    private fun readHeader(lines: Iterator<String>): Map<String,String>? {
        val symbols = mutableMapOf<String,String>()
        var timeScale = false
        var opened = false
        var closed = false
        fun next() = if (lines.hasNext()) lines.next() else null
        while (lines.hasNext()) {
            when (val line = lines.next()) {
                "\$date", "\$version" -> if (opened || next() == null || next() != "\$end") return null
                "\$timescale" -> {
                    if (opened || timeScale || next() != "1ps" || next() != "\$end") return null
                    timeScale = true
                }
                "\$scope module tb \$end" -> if (opened || !timeScale) return null else opened = true
                "\$upscope \$end" -> if (!opened || closed) return null else closed = true
                "\$enddefinitions \$end" -> return symbols.takeIf { closed && it.values.containsAll(ports.keys) }
                else -> {
                    if (!opened || closed) return null
                    val m = definition.matchEntire(line) ?: return null
                    val (kind,size,id,name,msb) = m.destructured
                    val width = ports[name] ?: if (name in setOf("f","fields","n")) 32 else return null
                    val type = when {
                        name == "observed" -> "wire"
                        name in ports -> "reg"
                        else -> "integer"
                    }
                    val range = if (width == 1) "" else (width-1).toString()
                    if (type != kind || size != width.toString() || msb != range || name in symbols.values ||
                        symbols.put(id,name) != null) return null
                }
            }
        }
        return null
    }

    private fun matches(lines: Iterator<String>, symbols: Map<String,String>,
                        stimuli: List<String>, outputs: List<String>): Boolean {
        var half = -1
        val last = stimuli.size * 2
        val changed = mutableSetOf<String>()
        val state = mutableMapOf<String,String>()
        fun complete(): Boolean {
            if ("clk" !in changed || state["clk"] != (half%2).toString()) return false
            if (half == last || half%2 == 1) return true
            val cycle = half/2
            return "${state["reset"]} ${state["stimulus"]}" == stimuli[cycle] && state["observed"] == outputs[cycle]
        }
        for (line in lines) {
            if (line.startsWith("#")) {
                if (half >= 0 && !complete()) return false
                half++
                if (half > last || line != "#${half*HALF_PERIOD}") return false
                changed.clear()
                continue
            }
            if (line == "\$end" || line == "\$dumpall" || line == "\$dumpvars" ||
                line.startsWith("\$comment ") && line.endsWith(" \$end")) continue
            if (half < 0) return false
            val bus = line.startsWith('b')
            val change = (if (bus) vector else scalar).matchEntire(line) ?: return false
            val (bits,id) = change.destructured
            val name = symbols[id] ?: return false
            if (!changed.add(name)) return false
            val width = ports[name] ?: 32
            if (bus != (width != 1) || bits.length > width) return false
            if (name !in ports) continue
            if (half == last && name != "clk") return false
            if (half%2 == 1 && (name == "reset" || name == "stimulus")) return false
            state[name] = if (bus) hex(bits,width) else bits
        }
        return half == last && complete()
    }

    /** The driver uses %h. A mixed unknown nibble is uppercase, a uniform one is lowercase. */
    private fun hex(raw: String, width: Int): String {
        val pad = if (raw.first() in "xz") raw.first() else '0'
        val bits = raw.padStart(width,pad)
        return buildString(width/4) {
            for (i in bits.indices step 4) {
                val digit = bits.substring(i,i+4)
                append(when {
                    digit == "xxxx" -> 'x'
                    digit == "zzzz" -> 'z'
                    'x' in digit -> 'X'
                    'z' in digit -> 'Z'
                    else -> digit.toInt(2).digitToChar(16).lowercaseChar()
                })
            }
        }
    }
}
