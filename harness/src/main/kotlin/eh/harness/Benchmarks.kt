package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import eh.vlsi.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

/** Dispatch by declared domain. User input cannot add, replace or weaken any verification policy. */
class Policies(private val domains: Map<String, PolicySource>) : PolicySource {
    private fun get(domain: String) = domains[domain] ?: fail(Code.UNSUPPORTED,"Unsupported engineering domain")
    override fun forDomain(domain: String, mode: Mode) = get(domain).forDomain(domain,mode)
    override fun forRevision(revision: Revision, mode: Mode) = get(revision.domain).forRevision(revision,mode)
}

internal enum class Suite {
    PHYSICAL, T1, T2, T3, T4, T5, T6, T7;

    val prefix get() = name.lowercase()
    val sources get() = buildList {
        add("$prefix.sv")
        if (this@Suite == T5 || this@Suite == T7) add("rv32.sv")
        if (this@Suite == T6 || this@Suite == T7) add("memory.sv")
    }
}

internal object BenchmarkPolicies : PolicySource {
    override fun forDomain(domain: String, mode: Mode): Policy {
        ensure(mode == Mode.STANDARD,Code.POLICY) { "Benchmark policy is fixed" }
        val checks = when (domain) {
            "bench-physical" -> listOf("routing","timing")
            "bench-rtl" -> listOf("rtl-sim","synthesis","mapped-sim")
            else -> fail(Code.UNSUPPORTED,"Unknown benchmark")
        }
        return Policy(mode,checks.sorted(),buildJsonObject {
            put("version","vlsi-bench-1")
            put("trustedInputs","bundled-only")
        })
    }
}

internal class Benchmarks(private val gateway: Gateway) {
    private val repo = gateway.repo
    private val runner = gateway.runner
    private val cas = repo.cas

    fun tools(queue: (String,JsonObject) -> JsonElement) = listOf(
        Tool("benchmark_run","Queue a fixed public benchmark. Read task_status and its proof. The project HEAD is unchanged.",
            listOf("idempotencyKey","suite"),mapOf("idempotencyKey" to identifier, "suite" to enumField<Suite>()),true) {
            queue("benchmark_run",it)
        }
    )

    private fun bundled(folder: String, name: String, representation: String): Artifact {
        val bytes = javaClass.getResourceAsStream("/eh/bench/$folder/$name")?.use { it.readBytes() }
            ?: fail(Code.INTEGRITY,"Missing packaged benchmark $name")
        return Artifact(name,cas.put(bytes),"text/plain",representation,true)
    }

    private fun input(ctx: TaskContext, suite: Suite): Revision {
        val folder = if (suite == Suite.PHYSICAL) "physical" else "rtl"
        val files = when (suite) {
            Suite.PHYSICAL -> listOf(
                bundled(folder,"chain.v","rtl"),bundled(folder,"chain.sdc","constraint"),
                bundled(folder,"tutorial.lib","technology"),bundled(folder,"tutorial.lef","technology"),
                bundled(folder,"route.tcl","experiment"),bundled(folder,"chain.tcl","experiment"))
            else -> suite.sources.map { bundled(folder,it,"rtl") } + listOf(
                bundled(folder,"tb.sv","experiment"), bundled(folder,"oracles.py","reference"),
                bundled(folder,"${suite.prefix}.in","stimulus"), bundled(folder,"${suite.prefix}.out","reference"))
        }
        val tech = Artifact("technology.json",cas.json(buildJsonObject {
            put("suite",suite.name)
            put("version","vlsi-bench-1")
            put("data",json(files.filter { it.representation == "technology" }.associate { it.name to it.blob.hash }))
            put("foundryQualified",false)
        }),"application/json","technology",true)
        return Revision(ctx.project,null,"bench-$folder",Technology("tutorial-$folder","1",tech.blob.hash),
            (files + tech).sortedBy { it.name },emptyList())
    }

    fun run(ctx: TaskContext, args: JsonObject): JsonObject {
        val suite = Suite.valueOf(args.string("suite"))
        val fixture = input(ctx,suite)
        val evidence = repo.evaluate(fixture,Mode.STANDARD,Verifier { revision, policy ->
            val results = when (suite) {
                Suite.PHYSICAL -> physical(revision,ctx)
                else -> RtlBenchmark(repo,runner,ctx,suite,revision).verify()
            }
            Evidence(revision.hash(),revision.artifacts.associate { it.name to it.blob.hash },revision.technology,
                policy,policy.hash(),results.sortedBy { it.name })
        })
        return JsonObject(proofSummary(evidence) + ("suite" to JsonPrimitive(suite.name)))
    }

    private fun physical(input: Revision, ctx: TaskContext): List<Check> {
        val expected = mapOf(
            "A" to setOf("PIN A","x0 A"), "Y" to setOf("PIN Y","x3 Y"), "stage0" to setOf("x0 Y","x1 A"),
            "stage1" to setOf("x1 Y","x2 A"), "stage2" to setOf("x2 Y","x3 A"))
        fun netlistValid(def: String): Boolean {
            val lines = def.substringAfter("\nNETS 5 ;","").substringBefore("END NETS")
            val actual = Regex("""(?m)^\s*-\s+(\w+)\s+([^;]*);""").findAll(lines).toList()
            if (actual.size != expected.size || actual.map { it.groupValues[1] }.toSet() != expected.keys ||
                def.lineSequence().count { "EHINV + PLACED" in it } != 4 || "END DESIGN" !in def) return false
            return actual.all { m ->
                val body = m.groupValues[2]
                val terms = Regex("""\(\s*(PIN|x[0-3])\s+([AY])\s*\)""").findAll(body).map { "${it.groupValues[1]} ${it.groupValues[2]}" }.toList()
                terms.size == 2 && terms.toSet() == expected[m.groupValues[1]] && "+ ROUTED metal" in body
            }
        }
        fun check(route: Boolean): Check {
            val name = if (route) "routing" else "timing"
            val engine = if (route) "openroad" else "sta"
            return try {
                repo.workspace.transient { dir ->
                    val program = runner.tools.find(engine) ?: fail(Code.UNSUPPORTED,"$engine unavailable")
                    val version = runner.version(engine,listOf("-version"),ctx.token,dir)
                    for (file in input.artifacts) cas.copy(file.blob,Files.createFile(dir.resolve(file.name)))
                    val command = if (route) listOf("-no_init","-no_settings","-no_splash","-threads","1","-exit","route.tcl")
                        else listOf("-no_init","-no_splash","-exit","chain.tcl")
                    val run = runner.run(program,command,dir,Resources(1,512,96,2),ctx.token)
                    val log = run.log
                    val artifacts = mutableListOf(Artifact("$engine.log",cas.put(log),"text/plain","evidence"))
                    fun output(filename: String, ir: String): Path? {
                        val file = dir.resolve(filename)
                        if (!Files.isRegularFile(file)) return null
                        artifacts += Artifact(filename,cas.put(file),"text/plain",ir)
                        return file
                    }
                    val slack = Regex("""(?m)^worst slack max\s+(\S+)""").findAll(log).singleOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
                    val complete = run.exit == 0 && slack?.isFinite() == true && "Error:" !in log && "[ERROR" !in log &&
                        log.lineSequence().count { "(EHINV)" in it } == 4 && "slack (" in log
                    val status = if (route) {
                        val def = output("routed.def","layout")
                        val report = output("violations.rpt","evidence")
                        val guide = output("routing.guide","layout")
                        val violations = Regex("""Number of violations = (\d+)""").findAll(log).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                        when {
                            !complete || "EH_ROUTE_COMPLETE" !in log || def == null || report == null || guide == null ||
                                violations == null || Files.size(guide) == 0L -> Outcome.ERROR
                            !netlistValid(Files.readString(def)) || Files.size(report) != 0L || violations != 0 || slack!! < 0 -> Outcome.FAIL
                            else -> Outcome.PASS
                        }
                    } else when {
                        !complete || "EH_STA_COMPLETE" !in log -> Outcome.ERROR
                        abs(slack!! - .516) > .00001 -> Outcome.FAIL
                        else -> Outcome.PASS
                    }
                    val summary = when {
                        status != Outcome.PASS -> "Incomplete or inconsistent $engine report. Inspect $engine.log"
                        route -> "Four placed inverters and five routed signal nets with matching terminals. Zero DRT violations"
                        else -> "Four measured path increments match the tutorial Liberty budget"
                    }
                    Check(name,status,engine,version,buildJsonObject {
                        put("command",json(command))
                        put("periodNs",1)
                        put("loadPf", .01)
                        put("signalOnly",true)
                        put("rc",if (route) "global-route estimate" else "ideal wires")
                        put("timeoutSeconds",runner.governor.limits.processSeconds)
                    },if (status == Outcome.PASS) emptyList() else listOf(Diagnostic("BENCHMARK",summary,Severity.ERROR)),
                        artifacts,if (slack?.isFinite() == true) mapOf("slack" to Quantity(slack,"ns")) else emptyMap(),summary)
                }
            } catch (e: HarnessFailure) { incident(name,engine,e) }
        }
        val sta = check(false)
        ctx.progress(40,buildJsonObject { put("timing",sta.status.name) })
        return listOf(sta,check(true))
    }
}
