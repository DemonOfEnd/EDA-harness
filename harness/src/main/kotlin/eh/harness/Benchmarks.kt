package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import eh.vlsi.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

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
                    val stored = cas.put(run.log)
                    val log = cas.text(stored)
                    val artifacts = mutableListOf(Artifact("$engine.log",stored,"text/plain","evidence"))
                    fun output(filename: String, ir: String): Blob? {
                        val file = dir.resolve(filename)
                        if (!Files.isRegularFile(file,NOFOLLOW_LINKS)) return null
                        val blob = cas.put(file)
                        artifacts += Artifact(filename,blob,"text/plain",ir)
                        return blob
                    }
                    val timing = TutorialTiming.read(log,route)
                    val status = if (route) {
                        val def = output("routed.def","layout")
                        val report = output("violations.rpt","evidence")
                        val guide = output("routing.guide","layout")
                        val violations = Regex("""(?m)^\[INFO DRT-\d+] +Number of violations = (\d+)\.\s*$""")
                            .findAll(log).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                        when {
                            run.exit != 0 || timing == null || def == null || report == null || guide == null ||
                                violations == null || def.bytes !in 1..65536L || guide.bytes !in 1..65536L -> Outcome.ERROR
                            !timing.meetsBudget || report.bytes != 0L || violations != 0 -> Outcome.FAIL
                            !TutorialLayout.valid(cas.text(def),cas.text(guide)) -> Outcome.FAIL
                            else -> Outcome.PASS
                        }
                    } else when {
                        run.exit != 0 || timing == null -> Outcome.ERROR
                        !timing.meetsBudget -> Outcome.FAIL
                        else -> Outcome.PASS
                    }
                    val summary = when {
                        status != Outcome.PASS -> "Incomplete or inconsistent $engine report. Inspect $engine.log"
                        route -> "Five connected signal nets reach all ten terminals without a cross-net contact. Zero DRT violations"
                        else -> "Four measured path increments match the tutorial Liberty budget"
                    }
                    Check(name,status,engine,version,buildJsonObject {
                        put("command",json(command))
                        put("pathContract",TutorialTiming.VERSION)
                        if (route) put("layoutContract",TutorialLayout.VERSION)
                        put("periodNs",1)
                        put("loadPf", .01)
                        put("signalOnly",true)
                        put("rc",if (route) "global-route estimate" else "ideal wires")
                        put("timeoutSeconds",runner.governor.limits.processSeconds)
                    },if (status == Outcome.PASS) emptyList() else listOf(Diagnostic("BENCHMARK",summary,Severity.ERROR)),
                        artifacts,timing?.let { mapOf("slack" to Quantity(it.slack,"ns"),
                            "arrival" to Quantity(it.arrival,"ns"),"required" to Quantity(it.required,"ns")) }
                            ?: emptyMap(),summary)
                }
            } catch (e: HarnessFailure) { incident(name,engine,e) }
        }
        val sta = check(false)
        ctx.progress(40,buildJsonObject { put("timing",sta.status.name) })
        return listOf(sta,check(true))
    }
}
