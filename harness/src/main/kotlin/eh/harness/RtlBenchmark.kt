package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import eh.vlsi.incident
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Fixed, packaged fixtures only. No path, HDL, script or CLI argument comes from the client. */
internal class RtlBenchmark(
    private val repo: Repository, private val runner: ProcessRunner, private val ctx: TaskContext,
    private val suite: Suite, private val input: Revision
) {
    private val cas = repo.cas
    private val budget = Resources(1,384,96,4)
    private val stimuli = cas.text(input.artifact("${suite.prefix}.in").blob).trimEnd().lines()
    private val expected = cas.text(input.artifact("${suite.prefix}.out").blob).trimEnd().lines()
    private fun program(name: String) = runner.tools.find(name) ?: fail(Code.UNSUPPORTED,"Missing $name")
    private fun put(dir: Path, file: Artifact, name: String = file.name) {
        cas.copy(file.blob,Files.createFile(dir.resolve(name)))
    }

    private fun collect(dir: Path, name: String, kind: String = "evidence", cap: Long = 8*MIB): Artifact? {
        val file = dir.resolve(name)
        if (!Files.isRegularFile(file,NOFOLLOW_LINKS) || Files.size(file) !in 1..cap) return null
        return Artifact(name,cas.put(file),"text/plain",kind)
    }

    fun verify(): List<Check> {
        val rtl = simulate(null)
        ctx.progress(25,buildJsonObject { put(rtl.name,rtl.status.name) })
        val synth = synthesize()
        ctx.progress(60,buildJsonObject { put(synth.name,synth.status.name) })
        val mapped = if (synth.status == Outcome.PASS) simulate(synth.artifacts.single { it.name == "gates.v" })
        else Check("mapped-sim",Outcome.NOT_RUN,"iverilog","blocked",buildJsonObject {},
            listOf(Diagnostic("NO_NETLIST","Synthesis did not produce a verified netlist",Severity.ERROR)))
        return listOf(rtl,synth,mapped)
    }

    private fun simulate(netlist: Artifact?): Check {
        val name = if (netlist == null) "rtl-sim" else "mapped-sim"
        var version = "unavailable"
        return try {
            repo.workspace.transient { dir ->
                val files = mutableListOf<Artifact>()
                val compiler = program("iverilog")
                val runtime = program("vvp")
                version = runner.version("iverilog",listOf("-V"),ctx.token,dir)
                val runVersion = runner.version("vvp",listOf("-V"),ctx.token,dir)
                val designs = if (netlist == null) suite.sources.map(input::artifact) else listOf(netlist)
                designs.forEach { put(dir,it) }
                put(dir,input.artifact("tb.sv"))
                put(dir,input.artifact("${suite.prefix}.in"),"stimulus.hex")
                val compile = listOf("-g2012","-s","tb","-o","sim") + designs.map { it.name } + "tb.sv"
                val run = listOf("-n","sim")
                val config = buildJsonObject {
                    put("runtime",runVersion)
                    put("traceContract",RtlTrace.VERSION)
                    put("driver",input.artifact("tb.sv").blob.hash)
                    put("stimulus",input.artifact("${suite.prefix}.in").blob.hash)
                    put("compile",json(compile))
                    put("run",json(run))
                    put("oracle",input.artifact("${suite.prefix}.out").blob.hash)
                    put("sources",json(designs.associate { it.name to it.blob.hash }))
                    put("timeoutSeconds",runner.governor.limits.processSeconds)
                    put("referenceSamples",expected.size)
                    put("sampleOffsetPs",4000)
                    put("periodPs",10000)
                }
                fun report(outcome: Outcome, summary: String) = Check(name,outcome,"iverilog",version,config,
                    if (outcome == Outcome.PASS) emptyList() else listOf(Diagnostic("RTL_TRACE",summary,Severity.ERROR)),
                    files,if (outcome == Outcome.PASS) mapOf("samples" to Quantity(expected.size.toDouble(),"cycles")) else emptyMap(),summary)
                val cc = runner.run(compiler,compile,dir,budget.copy(processes=6),ctx.token)
                files += Artifact("compile.log",cas.put(cc.log),"text/plain","evidence")
                if (cc.exit != 0 || !Files.isRegularFile(dir.resolve("sim"),NOFOLLOW_LINKS)) {
                    return@transient report(Outcome.ERROR,"Icarus compilation failed")
                }
                val result = runner.run(runtime,run,dir,budget,ctx.token)
                files += Artifact("simulation.log",cas.put(result.log),"text/plain","evidence")
                val waveform = collect(dir,"trace.vcd","waveform")
                if (waveform != null) files += waveform
                if (result.exit != 0 || waveform == null) return@transient report(Outcome.ERROR,"Runtime failed or waveform missing")
                val trace = RtlTrace.verify(stimuli,expected,result.log,cas.text(waveform.blob))
                report(trace.status,trace.message)
            }
        } catch (e: HarnessFailure) { incident(name,"iverilog",e,version) }
    }

    private fun synthesize(): Check {
        var version = "unavailable"
        return try {
            repo.workspace.transient { dir ->
                val synth = program("yosys")
                version = runner.version("yosys",listOf("-V"),ctx.token,dir)
                suite.sources.forEach { put(dir,input.artifact(it)) }
                val script = """
                    read_verilog -sv ${suite.sources.joinToString(" ")}
                    hierarchy -check -top top
                    synth -top top -flatten -noabc
                    check -assert
                    tee -o stats.json stat -json
                    write_verilog -noattr gates.v
                """.trimIndent() + "\n"
                Files.writeString(dir.resolve("synth.ys"),script)
                val command = listOf("-q","-l","synthesis.log","-s","synth.ys")
                val run = runner.run(synth,command,dir,budget,ctx.token)
                val files = mutableListOf(Artifact("synth.ys",cas.put(script),"text/plain","experiment"),
                    Artifact("console.log",cas.put(run.log),"text/plain","evidence"))
                val log = collect(dir,"synthesis.log")
                val stat = collect(dir,"stats.json")
                val result = collect(dir,"gates.v","logic")
                files += listOfNotNull(log,stat,result)
                val cells = stat?.let { statistics(cas.text(it.blob)) }
                val ok = run.exit == 0 && result != null && cells != null && log != null &&
                    validNetlist(cas.text(result.blob)) && "Found and reported 0 problems." in cas.text(log.blob)
                val summary = if (ok) "Checked a flattened generic netlist with $cells cells and no remaining processes"
                    else "Yosys synthesis or validation of the netlist failed"
                Check("synthesis",if (ok) Outcome.PASS else Outcome.ERROR,"yosys",version,buildJsonObject {
                    put("command",json(command))
                    put("technologyMapping",false)
                    put("timeoutSeconds",runner.governor.limits.processSeconds)
                },if (ok) emptyList() else listOf(Diagnostic("SYNTHESIS",summary,Severity.ERROR)),files,
                    if (ok) mapOf("genericCells" to Quantity(cells!!.toDouble(),"cells")) else emptyMap(),summary)
            }
        } catch (e: HarnessFailure) { incident("synthesis","yosys",e,version) }
    }

    companion object {
        internal fun statistics(text: String): Int? = runCatching {
            val modules = Canonical.parse<JsonObject>(text).getValue("modules").jsonObject
            val top = modules.getValue("\\top").jsonObject
            fun n(field: String) = top.getValue(field).jsonPrimitive.int
            val total = n("num_cells")
            val counts = top.getValue("num_cells_by_type").jsonObject.values.map { it.jsonPrimitive.int }
            total.takeIf {
                modules.size == 1 && n("num_ports") == 4 && n("num_port_bits") == 386 &&
                    n("num_memories") == 0 && n("num_processes") == 0 && total > 0 &&
                    counts.all { count -> count > 0 } && counts.sumOf { count -> count.toLong() } == total.toLong()
            }
        }.getOrNull()

        internal fun validNetlist(text: String): Boolean {
            if ('$' in text || '`' in text || '"' in text || '\u0000' in text) return false
            val code = text.removePrefix("/*").substringAfter("*/",text).trim()
            return !code.contains("/*") && code.startsWith("module top(") && code.endsWith("endmodule") &&
                Regex("""\bmodule\b""").findAll(code).count() == 1 && Regex("""\bendmodule\b""").findAll(code).count() == 1 &&
                !Regex("""\b(initial|include|import|export|specify|task|function|force|release|primitive|bind|fork)\b""").containsMatchIn(code)
        }
    }
}
