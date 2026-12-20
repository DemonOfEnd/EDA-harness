package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS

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
              wire drive_fault;
              actual instance0(.i(i), .o(observed), .drive_fault(drive_fault));
              always @* assert(!drive_fault && observed == ($rhs));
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

        [collect dut]
        group o drive_fault

        [strategy local]
        use sat
        depth 1
    """).trimIndent() + "\n"

    /** No cut at o is allowed. Check the actual partition boundary, not just the requested grouping. */
    private fun partition(output: Path, gate: CellFunction, files: MutableList<Artifact>): String? {
        val dir = output.resolve("partitions")
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return null
        val path = Files.newDirectoryStream(dir, "*.json").use { it.singleOrNull() } ?: return null
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) !in 1..131072) return null
        val descriptor = repo.cas.put(path)
        files += Artifact("eqy-partition.json", descriptor, "application/json", "evidence")
        val doc = try { Canonical.codec.parseToJsonElement(repo.cas.text(descriptor)) as? JsonObject }
            catch (_: IllegalArgumentException) { null } ?: return null
        val part = doc["partition"] as? JsonObject ?: return null
        val name = (part["name"] as? JsonPrimitive)?.content ?: return null
        fun bits(width: Int) = JsonArray((0 until width).map { JsonPrimitive(it) })
        if (name !in setOf("dut.drive_fault", "dut.o") || path.fileName.toString() != "$name.json" ||
            part["inbits"] != buildJsonObject { put("i", bits(gate.inputs.size)) } ||
            part["outbits"] != buildJsonObject { put("drive_fault", bits(1)); put("o", bits(gate.outputs.size)) } ||
            part["crossbits"] != JsonObject(emptyMap())) return null
        return name
    }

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
            put("model", Verilog.MODEL)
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
            source("expected.v", RtlIR.from(gate).verilog(checkDrives = true).replaceFirst("module expected(", "module dut("))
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
        val partition = if (assertions) null else partition(output, gate, files)
        val completion = run.log.lineSequence().singleOrNull { "] DONE (" in it }
        val proven = if (assertions) marker == "PASS" && "returned pass for basecase" in run.log &&
            "returned pass for induction" in run.log && "successful proof by k-induction" in run.log
        else partition != null && "Successfully proved designs equivalent" in run.log &&
            run.log.lineSequence().count { it.endsWith("Successfully proved equivalence of partition $partition") } == 1
        val refuted = if (assertions) marker == "FAIL" else partition != null &&
            run.log.lineSequence().count { it.endsWith("Failed to prove equivalence of partition $partition") } == 1
        val status = when {
            run.exit == 0 && has("PASS") && !has("FAIL") && proven && completion?.endsWith("DONE (PASS, rc=0)") == true &&
                traces.isEmpty() -> Outcome.PASS
            run.exit == 2 && has("FAIL") && !has("PASS") && traces.isNotEmpty() &&
                refuted && completion?.endsWith("DONE (FAIL, rc=2)") == true -> Outcome.FAIL
            else -> Outcome.ERROR
        }
        for (tag in listOf("PASS","FAIL","status")) if (has(tag)) {
            files += Artifact("$engine-$tag.txt", repo.cas.put(output.resolve(tag)), "text/plain", "evidence")
        }
        val message = when (status) {
            Outcome.PASS -> if (assertions) "Proved the ${gate.name} output and drive contract by induction" else "Proved equivalence of the output and drive partition"
            Outcome.FAIL -> "Counterexample for ${gate.name} (see waveform)"
            else -> "Inconclusive $engine result or missing proof artifacts (exit ${run.exit})"
        }
        Check(check, status, engine, version, config, if (status == Outcome.PASS) emptyList() else
            listOf(Diagnostic("FORMAL_RESULT", message, Severity.ERROR)), files, observation = message)
    }
}
