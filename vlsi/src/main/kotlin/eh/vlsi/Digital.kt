package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import java.nio.file.*

fun incident(name: String, engine: String, e: HarnessFailure, version: String = "unavailable"): Check {
    if (e.code == Code.CANCELLED || e.code == Code.INTEGRITY) throw e
    val status = when (e.code) {
        Code.TIMEOUT -> Outcome.TIMEOUT
        Code.UNSUPPORTED -> Outcome.UNSUPPORTED
        else -> Outcome.ERROR
    }
    return Check(name, status, engine, version, buildJsonObject {},
        listOf(Diagnostic(e.code.name, e.message.take(1024), Severity.ERROR)))
}

class Digital(private val repo: Repository, private val runner: ProcessRunner, private val token: Cancellation) {
    private val job = Resources(1, 256, 64, 4)
    private fun file(name: String, text: String, ir: String = "evidence") =
        Artifact(name, repo.cas.put(text), "text/plain", ir)

    internal fun program(name: String) = runner.tools.find(name) ?: fail(Code.UNSUPPORTED, "$name not installed")

    fun simulate(circuit: Circuit, gate: CellFunction): Check = repo.workspace.transient { dir ->
        val compiler = program("iverilog")
        val runtime = program("vvp")
        val version = runner.version("iverilog", listOf("-V"), token, dir)
        val runtimeVersion = runner.version("vvp", listOf("-V"), token, dir)
        val design = Verilog.switches(circuit, gate)
        val stimulus = Verilog.stimulus(gate)
        val files = mutableListOf(file("switches.v", design, "switch-model"), file("tb.v", stimulus, "experiment"))
        Files.writeString(dir.resolve("switches.v"), design)
        Files.writeString(dir.resolve("tb.v"), stimulus)
        val cc = runner.run(compiler, listOf("-g2012", "-s", "tb", "-o", "sim", "switches.v", "tb.v"), dir, job.copy(processes=6), token)
        files += file("compile.log", cc.log)
        val config = buildJsonObject {
            put("runtime", runtimeVersion)
            put("language", "IEEE-1800-2012")
            put("level", "MOS switch")
            put("trace", SwitchTrace.VERSION)
            put("vectors", 1 shl gate.inputs.size)
            put("timeoutSeconds", runner.governor.limits.processSeconds)
        }
        fun done(status: Outcome, report: String) = Check("simulation", status, "iverilog", version, config,
            if (status == Outcome.PASS) emptyList() else listOf(Diagnostic("SWITCH_SIM", report, Severity.ERROR)),
            files, observation = report)
        if (cc.exit != 0 || !Files.isRegularFile(dir.resolve("sim"))) return@transient done(Outcome.ERROR, "Compilation failed")
        val simulation = runner.run(runtime, listOf("-n", "sim"), dir, job, token)
        files += file("simulation.log", simulation.log)
        val vcd = dir.resolve("trace.vcd")
        if (!Files.isRegularFile(vcd, LinkOption.NOFOLLOW_LINKS) || Files.size(vcd) !in 1..8*MIB) {
            return@transient done(Outcome.ERROR, "Missing, empty or oversized switch waveform")
        }
        val waveform = repo.cas.put(vcd)
        files += Artifact("trace.vcd", waveform, "text/plain", "waveform")
        if (simulation.exit != 0) return@transient done(Outcome.ERROR, "Switch simulation failed")
        val errors = checkTrace(gate, simulation.log.lines(), repo.cas.text(waveform))
        if (errors == null) done(Outcome.ERROR, "Incomplete switch simulation or VCD and sample log disagree")
        else if (errors.isNotEmpty()) done(Outcome.FAIL, errors.joinToString(", "))
        else done(Outcome.PASS, "Matched all ${gate.truth().size} input vectors on the extracted transistor network")
    }

    fun formal(circuit: Circuit, gate: CellFunction): Check = repo.workspace.transient { dir ->
        val yosys = program("yosys")
        val version = runner.version("yosys", listOf("-V"), token, dir)
        val design = Verilog.extracted(circuit, gate)
        val oracle = Verilog.golden(gate)
        val miter = Verilog.miter(gate)
        val source = design + oracle + miter
        val script = """
            read_verilog -formal proof.v
            prep -top miter -flatten
            memory_map
            opt_clean
            check -assert
            sat -verify -prove mismatch 0 -show-inputs -show-outputs -dump_json witness.json
        """.trimIndent() + "\n"
        Files.writeString(dir.resolve("proof.v"), source)
        Files.writeString(dir.resolve("proof.ys"), script)
        val r = runner.run(yosys, listOf("-Q", "-T", "-s", "proof.ys"), dir, job, token)
        val artifacts = mutableListOf(file("proof.v", source, "rtl"),file("reference.v",oracle,"rtl"),
            file("proof.ys", script, "experiment"),file("yosys.log", r.log))
        val witness = dir.resolve("witness.json")
        val wave = when {
            Files.notExists(witness, LinkOption.NOFOLLOW_LINKS) -> null
            Files.isRegularFile(witness, LinkOption.NOFOLLOW_LINKS) && Files.size(witness) in 1..8192 -> {
                val snapshot = repo.cas.put(witness)
                artifacts += Artifact("witness.json", snapshot, "application/json", "waveform")
                repo.cas.text(snapshot, 8192)
            }
            else -> ""
        }
        val (status, observation) = SatEvidence.read(r.exit, r.log, wave, gate.inputs.size)
        Check("equivalence", status, "yosys", version, buildJsonObject {
            put("proof", "combinational-miter")
            put("inputs", gate.inputs.size)
            put("model", Verilog.MODEL)
            put("abstraction", "2-state directed CMOS paths to VDD and GND, requires independent ERC and switch checks")
        }, if (status == Outcome.PASS) emptyList() else listOf(Diagnostic("YOSYS_SAT", observation, Severity.ERROR)),
            artifacts, observation = observation)
    }

    companion object {
        internal fun checkTrace(gate: CellFunction, lines: List<String>, trace: String): List<String>? {
            val events = lines.filter { it.startsWith("EH_") }
            if (events.size != (1 shl gate.inputs.size) + 1 || events.last() != "EH_DONE") return null
            val errors = checkRows(gate, events) ?: return null
            return errors.takeIf { SwitchTrace.matches(gate, events, trace) }
        }

        internal fun checkRows(gate: CellFunction, lines: List<String>): List<String>? {
            val actual = lines.filter { it.startsWith("EH_ROW") }
            if (actual.size != gate.truth().size) return null
            val pattern = Regex("EH_ROW ([01]{${gate.inputs.size}}) ([01xz]{${gate.outputs.size}})")
            val failures = mutableListOf<String>()
            for ((i, row) in actual.withIndex()) {
                val match = pattern.matchEntire(row) ?: return null
                val (input, output) = match.destructured
                if (input.toInt(2) != i) return null
                val expected = gate.expected(i)
                if (expected != output) failures += "$input expected $expected observed $output"
            }
            return failures
        }
    }
}
