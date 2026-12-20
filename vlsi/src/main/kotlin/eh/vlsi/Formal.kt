package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path

/** Fixed scripts and generated RTL only. No user-supplied Yosys, EQY or SBY commands. */
class Formal(private val repo: Repository, private val runner: ProcessRunner, private val token: Cancellation) {
    private val job = Resources(1, 512, 96, 8)

    /** Named arithmetic properties or minterms from the submitted truth table, independent of transistor extraction. */
    internal fun property(gate: CellFunction): String {
        val rhs = when (gate) {
            is FunctionTable -> gate.outputs.indices.joinToString(", ",prefix="{",postfix="}") { bit ->
                val terms = gate.rows.indices.filter { gate.rows[it][bit] == '1' }
                terms.joinToString(" | ",prefix="(",postfix=")") { row -> "(i == ${gate.inputs.size}'d$row)" }
            }
            Gate.INV -> "~i[0]"
            Gate.BUFFER -> "i[0]"
            Gate.NAND2 -> "~&i"
            Gate.NOR2 -> "~|i"
            Gate.AND2 -> "&i"
            Gate.OR2 -> "|i"
            Gate.XOR2 -> "^i"
            Gate.XNOR2 -> "~^i"
            Gate.MUX2 -> "i[0] ? i[1] : i[2]"
            Gate.HALF_ADDER -> "{^i, &i}"
            Gate.FULL_ADDER -> "{^i, (i[0] & i[1]) | (i[1] & i[2]) | (i[0] & i[2])}"
        }
        return """
            module contract(input [${gate.inputs.lastIndex}:0] i);
              wire [${gate.outputs.lastIndex}:0] observed;
              actual instance0(.i(i), .o(observed));
              always @* assert(observed == ($rhs));
            endmodule
        """.trimIndent() + "\n"
    }

    private fun driver(sby: Boolean) = (if (sby) """
        [options]
        mode prove
        depth 2

        [engines]
        smtbmc z3

        [script]
        read -formal proof.v
        prep -top contract
        memory_map
        opt_clean

        [files]
        proof.v
    """ else """
        [gold]
        read_verilog expected.v
        prep -top dut
        memory_map
        opt_clean

        [gate]
        read_verilog actual.v
        prep -top dut
        memory_map
        opt_clean

        [strategy local]
        use sat
        depth 1
    """).trimIndent() + "\n"

    fun prove(c: Circuit, gate: CellFunction, assertions: Boolean): Check = repo.workspace.transient { dir ->
        val engine = if (assertions) "sby" else "eqy"
        val check = if (assertions) "properties" else "partition-equivalence"
        val exe = runner.tools.find(engine) ?: fail(Code.UNSUPPORTED, "$engine not installed")
        val version = runner.version(engine, listOf("--version"), token, dir)
        val deps = if (assertions) listOf("yosys","yosys-smtbmc","z3") else listOf("yosys","make")
        for (dep in deps) ensure(runner.tools.find(dep) != null, Code.UNSUPPORTED) { "$engine requires $dep" }
        val config = buildJsonObject {
            put("yosys", runner.version("yosys", listOf("-V"), token, dir))
            if (assertions) put("z3", runner.version("z3", listOf("--version"), token, dir))
            put("method", if (assertions) "smtbmc-k-induction" else "partition-sat")
            put("depth", if (assertions) 2 else 1)
            put("contract", gate.contractId)
            put("timeoutSeconds", runner.governor.limits.processSeconds)
        }
        val files = mutableListOf<Artifact>()
        fun source(name: String, data: String, ir: String = "rtl") {
            Files.writeString(dir.resolve(name), data)
            files += Artifact(name, repo.cas.put(data), "text/plain", ir)
        }
        val rtl = Verilog.extracted(c, gate)
        if (assertions) source("proof.v", rtl + property(gate))
        else {
            source("actual.v", rtl.replaceFirst("module actual(", "module dut("))
            source("expected.v", Verilog.golden(gate).replaceFirst("module expected(", "module dut("))
        }
        val jobName = "verify.$engine"
        source(jobName, driver(assertions), "experiment")
        val run = runner.run(exe, listOf("-j","1",jobName), dir, job, token)
        files += Artifact("$engine.log", repo.cas.put(run.log), "text/plain", "evidence")
        val output = dir.resolve("verify")
        fun has(name: String) = Files.isRegularFile(output.resolve(name)) && Files.size(output.resolve(name)) > 0
        val traces = if (Files.isDirectory(output)) Files.walk(output).use { paths ->
            paths.filter { it.fileName.toString() == "trace.vcd" && Files.isRegularFile(it) && Files.size(it) > 0 }
                .sorted().limit(16).toList()
        } else emptyList<Path>()
        traces.forEachIndexed { index, path ->
            files += Artifact("counterexample$index.vcd", repo.cas.put(path), "text/plain", "waveform")
        }
        val marker = if (assertions && has("status")) Files.readString(output.resolve("status")).trim().substringBefore(' ') else null
        val proven = if (assertions) marker == "PASS" && "returned pass for basecase" in run.log &&
            "returned pass for induction" in run.log && "successful proof by k-induction" in run.log
        else "Successfully proved designs equivalent" in run.log && "Successfully proved equivalence of partition" in run.log
        val status = when {
            run.exit == 0 && has("PASS") && !has("FAIL") && proven && "DONE (PASS, rc=0)" in run.log &&
                traces.isEmpty() -> Outcome.PASS
            run.exit == 2 && has("FAIL") && !has("PASS") && traces.isNotEmpty() &&
                (!assertions || marker == "FAIL") && "DONE (FAIL, rc=2)" in run.log -> Outcome.FAIL
            else -> Outcome.ERROR
        }
        for (tag in listOf("PASS","FAIL","status")) if (has(tag)) {
            files += Artifact("$engine-$tag.txt", repo.cas.put(output.resolve(tag)), "text/plain", "evidence")
        }
        val message = when (status) {
            Outcome.PASS -> if (assertions) "Proved the ${gate.name} output contract by induction" else "Proved equivalence for all output partitions"
            Outcome.FAIL -> "Counterexample for ${gate.name} (see waveform)"
            else -> "Inconclusive $engine result or missing proof artifacts (exit ${run.exit})"
        }
        Check(check, status, engine, version, config, if (status == Outcome.PASS) emptyList() else
            listOf(Diagnostic("FORMAL_RESULT", message, Severity.ERROR)), files, observation = message)
    }
}
