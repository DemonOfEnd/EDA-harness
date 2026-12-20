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
internal data class Transition(
    val corner: String, val input: String, val output: String, val initial: Int, val final: Int,
    val inputRises: Boolean, val outputRises: Boolean, val delayPs: Double, val slewPs: Double
)

/** Characterize every sensitized, single-input transition. Fixed load, ideal supply, no layout parasitics. */
class Timing(private val repo: Repository, private val runner: ProcessRunner, private val token: Cancellation) {
    companion object {
        // Euler tour of the directed Boolean hypercube. Traverses each directed edge exactly once.
        internal fun vectors(inputs: Int): List<Int> {
            ensure(inputs in 1..8) { "Invalid characterization width" }
            val edges = IntArray(1 shl inputs) { inputs }
            val stack = ArrayDeque(listOf(0))
            val reverse = mutableListOf<Int>()
            while (stack.isNotEmpty()) {
                val at = stack.last()
                if (edges[at] == 0) reverse += stack.removeLast()
                else stack.addLast(at xor (1 shl --edges[at]))
            }
            return reverse.reversed()
        }

        private fun function(g: CellFunction, output: Int) = g.truth().indices.filter { g.expected(it)[output] == '1' }.joinToString(" + ") { row ->
            "(" + g.inputs.mapIndexed { i,name -> if (row and (1 shl (g.inputs.lastIndex-i)) == 0) "!$name" else name }
                .joinToString(" * ") + ")"
        }

        private fun library(g: CellFunction, measurements: List<Transition>): String = buildString {
            appendLine("library (eh_measured) {")
            appendLine(" delay_model : table_lookup; time_unit : \"1ns\"; voltage_unit : \"1V\";")
            appendLine(" current_unit : \"1mA\"; capacitive_load_unit (1,pf);")
            for (direction in listOf("rise","fall")) {
                appendLine(" input_threshold_pct_$direction : 50.0; output_threshold_pct_$direction : 50.0;")
                appendLine(" slew_lower_threshold_pct_$direction : 20.0; slew_upper_threshold_pct_$direction : 80.0;")
            }
            appendLine(" cell (EH_MEASURED) {")
            g.inputs.forEach { appendLine("  pin ($it) { direction : input; }") }
            g.outputs.forEachIndexed { index, output ->
                appendLine("  pin ($output) { direction : output; function : \"${function(g,index)}\";")
                for (input in g.inputs) {
                    val arcs = measurements.filter { it.input == input && it.output == output }
                    if (arcs.isEmpty()) continue
                    val sense = when {
                        arcs.all { it.inputRises == it.outputRises } -> "positive_unate"
                        arcs.none { it.inputRises == it.outputRises } -> "negative_unate"
                        else -> "non_unate"
                    }
                    appendLine("   timing () { related_pin : \"$input\"; timing_sense : $sense; timing_type : combinational;")
                    for ((rise, name) in listOf(true to "rise",false to "fall")) {
                        val subset = arcs.filter { it.outputRises == rise }
                        ensure(subset.map { it.corner }.distinct().size == LevelOne.corners.size, Code.ENGINE_ERROR) { "Incomplete arc $input to $output" }
                        appendLine("    cell_$name (scalar) { values (\"${subset.maxOf { it.delayPs }/1000}\"); }")
                        appendLine("    ${name}_transition (scalar) { values (\"${subset.maxOf { it.slewPs }/1000}\"); }")
                    }
                    appendLine("   }")
                }
                appendLine("  }")
            }
            appendLine(" }")
            appendLine("}")
        }
    }

    private fun extract(trace: Path, corner: Corner, seq: List<Int>, gate: CellFunction): List<Transition> {
        val separator = Regex("\\s+")
        val results = mutableListOf<Transition>()
        val thresholds = listOf(.2,.5,.8)
        Files.newBufferedReader(trace).use { r ->
            r.readLine()
            fun row() = r.readLine()?.trim()?.split(separator)?.map { it.toDouble() }
            var prev = row() ?: fail(Code.ENGINE_ERROR,"Empty timing trace")
            for (i in 1..seq.lastIndex) {
                val from = seq[i-1]
                val to = seq[i]
                val bit = Integer.numberOfTrailingZeros(from xor to)
                val input = gate.inputs[gate.inputs.lastIndex-bit]
                val crossings = gate.outputs.map { mutableMapOf<Int, Double>() }
                val start = i*5000.0
                while (prev.first()*1e12 < start + 4000) {
                    val next = row() ?: fail(Code.ENGINE_ERROR,"Truncated timing trace")
                    val t0 = prev[0]*1e12
                    val t1 = next[0]*1e12
                    if (t1 >= start) {
                        gate.outputs.forEachIndexed { j, _ ->
                            val old = prev[1+gate.inputs.size+j]
                            val now = next[1+gate.inputs.size+j]
                            thresholds.forEachIndexed { index, fraction ->
                                val target = corner.vdd*fraction
                                if ((old < target && now >= target) || (old > target && now <= target)) {
                                    val time = t0 + (t1-t0)*(target-old)/(now-old)
                                    ensure(crossings[j].put(index,time) == null,Code.VERIFICATION_FAILED) {
                                        "Multiple crossings of $fraction on ${gate.outputs[j]} at $from to $to"
                                    }
                                }
                            }
                        }
                    }
                    prev = next
                }
                for ((j, output) in gate.outputs.withIndex()) {
                    val measured = crossings[j]
                    if (gate.expected(from)[j] == gate.expected(to)[j]) {
                        ensure(measured.isEmpty(),Code.VERIFICATION_FAILED) { "Glitch on stable output $output at $from to $to" }
                        continue
                    }
                    ensure(measured.size == 3, Code.VERIFICATION_FAILED) { "Missing threshold on $output" }
                    val delay = measured.getValue(1) - (start+25.0)
                    val slew = abs(measured.getValue(2)-measured.getValue(0))
                    ensure(delay > 0 && slew > 0,Code.VERIFICATION_FAILED) { "Non-positive delay or slew on $output" }
                    results += Transition(corner.id,input,output,from,to,(to and (1 shl bit)) != 0,
                        gate.expected(to)[j] == '1',delay,slew)
                }
                token.check()
            }
        }
        return results
    }

    fun verify(c: Circuit, gate: CellFunction): Check = repo.workspace.transient { dir ->
        val sta = runner.tools.find("sta") ?: fail(Code.UNSUPPORTED,"OpenSTA not installed")
        val spice = runner.tools.find("ngspice") ?: fail(Code.UNSUPPORTED,"ngspice not installed")
        val version = runner.version("sta",listOf("-version"),token,dir)
        val spiceVersion = runner.version("ngspice",listOf("-v"),token,dir)
        val sequence = vectors(gate.inputs.size)
        val records = mutableListOf<Transition>()
        val files = mutableListOf<Artifact>()
        val config = buildJsonObject {
            put("method","measured worst single-input arcs, scalar Liberty")
            put("ngspice",spiceVersion)
            put("corners",LevelOne.corners.size)
            put("directedEdges",sequence.size-1)
            put("periodPs",1000)
            put("inputDelayPs",100)
            put("outputDelayPs",100)
            put("inputSlew20to80Ps",30)
            put("loadFf",10)
            put("parasitics",false)
        }
        fun done(status: Outcome, message: String, values: Map<String,Quantity> = emptyMap()) =
            Check("timing",status,"opensta",version,config,if (status == Outcome.PASS) emptyList() else
                listOf(Diagnostic("TIMING",message,Severity.ERROR)),files,values,message)
        fun source(name: String, content: String, ir: String) {
            Files.writeString(dir.resolve(name),content)
            files += Artifact(name,repo.cas.put(content),"text/plain",ir)
        }
        val demand = Resources(1,384,96,2)
        for (corner in LevelOne.corners) {
            val deck = LevelOne.deck(c,gate,corner,sequence)
            val id = "timing-${corner.id}"
            source("$id.cir",deck.source,"experiment")
            val run = runner.run(spice,listOf("-n","-b","$id.cir"),dir,demand,token)
            files += Artifact("$id.log",repo.cas.put(run.log),"text/plain","evidence")
            val trace = dir.resolve("trace.dat")
            if (Files.isRegularFile(trace)) files += Artifact("$id.dat",repo.cas.put(trace),"text/plain","waveform")
            val result = LevelOne.analyze(run.log,run.exit == 0 && LevelOne.traceComplete(run.log,trace,deck),deck,corner)
            if (result.status != Outcome.PASS) return@transient done(result.status,"$id ${result.message}")
            try { records += extract(trace,corner,sequence,gate) }
            catch (e: HarnessFailure) {
                if (e.code == Code.VERIFICATION_FAILED) return@transient done(Outcome.FAIL,e.message)
                throw e
            }
            Files.delete(trace)
        }
        files += Artifact("transitions.json",repo.cas.json(records),"application/json","evidence")
        source("measured.lib",library(gate,records),"technology")
        val io = gate.inputs + gate.outputs
        val ports = io.joinToString(", ") { (if (it in gate.inputs) "input " else "output ") + it }
        source("timing.v","module timing($ports);\nEH_MEASURED cell0(" +
            io.joinToString(", ") { ".$it($it)" } + ");\nendmodule\n","rtl")
        source("timing.sdc","""
            create_clock -name reference -period 1.0
            set_input_delay 0.1 -clock reference [all_inputs]
            set_output_delay 0.1 -clock reference [all_outputs]
            set_input_transition 0.03 [all_inputs]
            set_load 0.010 [all_outputs]
        """.trimIndent()+"\n","constraint")
        val pairs = records.map { it.input to it.output }.distinct()
        val driver = buildString {
            appendLine("read_liberty measured.lib")
            appendLine("read_verilog timing.v")
            appendLine("link_design timing")
            appendLine("read_sdc timing.sdc")
            appendLine("check_setup -verbose")
            pairs.forEach { (input,output) ->
                appendLine("report_checks -from [get_ports $input] -to [get_ports $output] -path_delay max -digits 6")
            }
            appendLine("report_worst_slack -max -digits 6")
            appendLine("puts EH_STA_DONE")
            appendLine("exit")
        }
        source("timing.tcl",driver,"experiment")
        val run = runner.run(sta,listOf("-no_init","-no_splash","-exit","timing.tcl"),dir,demand,token)
        files += Artifact("timing.log",repo.cas.put(run.log),"text/plain","evidence")
        val log = run.log
        val slack = Regex("""(?m)^worst slack max\s+(\S+)""").findAll(log).singleOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
        if (run.exit != 0 || slack == null || !slack.isFinite() || "EH_STA_DONE" !in log || "Error:" in log || "Warning:" in log ||
            log.lineSequence().count { "cell0/" in it && "(EH_MEASURED)" in it } != pairs.size ||
            log.lineSequence().count { "slack (" in it } != pairs.size) return@transient done(Outcome.ERROR,"Missing timing paths or diagnostics")
        val worst = records.maxOf { it.delayPs }
        if (abs(slack * 1000 - (800 - worst)) > .01) return@transient done(Outcome.ERROR,"Slack differs from the independent arc budget")
        val values = mapOf("slack" to Quantity(slack*1000,"ps"), "maxDelay" to Quantity(worst,"ps"))
        done(if (slack >= 0) Outcome.PASS else Outcome.FAIL, "${pairs.size} paths, ${records.size} measured transitions across three corners", values)
    }
}
