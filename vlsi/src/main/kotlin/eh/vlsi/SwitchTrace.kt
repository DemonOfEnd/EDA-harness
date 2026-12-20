package eh.vlsi

/** VCD subset emitted by the generated zero-delay switch testbench. It drives one word every ten ticks. */
internal object SwitchTrace {
    const val VERSION = "icarus-switch-vcd-v1"
    private val signal = Regex("\\\$var\\s+(wire|reg)\\s+(\\d+)\\s+(\\S+)\\s+([io])\\s+\\[(\\d+):0]\\s+\\\$end")
    private val vector = Regex("b([01xz]{1,32})\\s+(\\S+)")
    private val scalar = Regex("([01xz])(\\S+)")

    fun matches(gate: CellFunction, events: List<String>, trace: String): Boolean {
        val widths = mapOf("i" to gate.inputs.size, "o" to gate.outputs.size)
        val ports = mutableMapOf<String,String>()
        val values = mutableMapOf<String,String>()
        var depth = 0
        var root = false
        var body = false
        var tick = -1
        val stop = (1 shl gate.inputs.size) * 10

        for (entry in trace.lineSequence()) {
            val line = entry.trim()
            if (line.isEmpty()) continue
            if (line == "\$enddefinitions \$end") {
                if (body || !root || depth != 0 || ports.size != 2 || ports.values.toSet() != widths.keys) return false
                body = true
                continue
            }
            if (!body) {
                when {
                    line.startsWith("\$scope ") -> {
                        if (depth == 0) {
                            if (root || line != "\$scope module tb \$end") return false
                            root = true
                        }
                        depth++
                    }
                    line == "\$upscope \$end" -> if (--depth < 0) return false
                    depth == 1 && line.startsWith("\$var ") -> {
                        val match = signal.matchEntire(line) ?: return false
                        val (kind, size, id, name, msb) = match.destructured
                        val width = widths.getValue(name)
                        if ((kind == "reg") != (name == "i") || size.toIntOrNull() != width ||
                            msb.toIntOrNull() != width - 1 || ports.put(id, name) != null) return false
                    }
                }
                continue
            }
            if (line.startsWith("#")) {
                val next = line.substring(1).toIntOrNull() ?: return false
                if (next != (if (tick < 0) 0 else tick + 10) || next > stop) return false
                if (tick >= 0 && events.getOrNull(tick / 10) != "EH_ROW ${values["i"]} ${values["o"]}") return false
                tick = next
                continue
            }
            if (line.startsWith("$")) continue
            if (tick !in 0 until stop) return false
            val change = (if (line.startsWith('b')) vector else scalar).matchEntire(line) ?: return false
            val (bits, id) = change.destructured
            val name = ports[id] ?: continue // nested instance and series-stack signals
            val width = widths.getValue(name)
            if (bits.length > width || (width > 1 && !line.startsWith('b'))) return false
            // A shortened binary vector extends by zero, X or Z according to its leading digit.
            val fill = bits.first().takeIf { it == 'x' || it == 'z' } ?: '0'
            values[name] = bits.padStart(width, fill)
        }
        return tick == stop
    }
}
