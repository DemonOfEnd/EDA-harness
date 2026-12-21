package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import java.nio.file.Files

/** Reuse only conclusive measurements bound to the reference, executable hashes and full policy. */
class Experiments(
    private val repo: Repository, private val runner: ProcessRunner, private val domain: VlsiDomain
) {
    private lateinit var policy: Policy

    private fun environment(token: Cancellation): Map<String, String> = repo.workspace.transient { dir ->
        val values = sortedMapOf("electric" to ELECTRIC_SHA, "policy" to policy.hash(),
            "technology" to Canonical.hash(TechnologyIR()), "corners" to Canonical.hash(LevelOne.corners),
            "measurement" to TransientTrace.VERSION, "rtlModel" to "msb-first-case-v1",
            "formalModel" to Verilog.MODEL, "switchTrace" to SwitchTrace.VERSION,
            "java" to System.getProperty("java.runtime.version"))
        for ((name, arg) in mapOf("iverilog" to "-V", "vvp" to "-V", "yosys" to "-V", "ngspice" to "-v")) {
            val exe = runner.tools.find(name) ?: fail(Code.UNSUPPORTED, "Required optimizer tool $name is missing")
            values["$name.digest"] = Files.newInputStream(exe).use { sha256(it) }
            values["$name.version"] = runner.version(name, listOf(arg), token, dir)
        }
        values
    }

    private fun cached(project: String, key: String, intent: Intent, base: Revision, token: Cancellation): MeasuredDesign? {
        val existing = repo.db.read { c ->
            c.one("SELECT revision,proof,result FROM experiments WHERE project=? AND cache_key=?", project,key) {
                Triple(it.getString(1), it.getString(2), it.getString(3))
            }
        } ?: return null
        val (revision, proof, result) = existing
        val measurement = repo.cas.decode<MeasuredDesign>(repo.reference(project,result))
        val ev = repo.evidence(project,proof)
        val candidate = repo.cas.decode<Revision>(repo.reference(project,revision))
        ev.validate(candidate, policy)
        ensure(candidate.technology == base.technology && candidate.project == base.project &&
            (candidate == base || candidate.parent == base.hash()) && domain.intent(candidate) == intent &&
            measurement == MeasuredDesign(intent, revision, proof, Ppa.from(ev, candidate)), Code.INTEGRITY) {
            "Cached measurement is inconsistent"
        }
        candidate.artifacts.forEach { repo.cas.verify(it.blob) }
        ev.checks.flatMap { it.artifacts }.distinctBy { it.blob }.forEach { repo.cas.verify(it.blob) }
        if (measurement.metrics != null) {
            val circuit = domain.circuit(candidate)
            val area = circuit.devices.sumOf { it.width.toLong() * it.length }.toDouble()
            ensure(circuit == intent.build() && measurement.metrics.gateAreaLambda2 == area &&
                TransientTrace.validPvt(repo.cas, ev.checks, circuit, intent.gate, token), Code.INTEGRITY) {
                "Cache entry disagrees with transistor sizes or ngspice waveforms"
            }
        }
        return measurement
    }

    private fun measure(ctx: TaskContext, key: String, intent: Intent, base: Revision, reference: Boolean): MeasuredDesign {
        val candidate = if (reference) base else domain.create(ctx.project, base.hash(), intent, layout = "layout-drc" in policy.required)
        val ev = repo.evaluate(candidate, Mode.RESEARCH, domain)
        ctx.check()
        val unresolved = ev.checks.firstOrNull { it.status !in listOf(Outcome.PASS, Outcome.FAIL) }
        if (unresolved != null) {
            val code = when (unresolved.status) {
                Outcome.UNSUPPORTED -> Code.UNSUPPORTED
                Outcome.TIMEOUT -> Code.TIMEOUT
                else -> Code.ENGINE_ERROR
            }
            fail(code, "Inconclusive ${unresolved.name}", buildJsonObject { put("proof", ev.hash()) })
        }
        val measured = MeasuredDesign(intent, candidate.hash(), ev.hash(), Ppa.from(ev, candidate))
        val result = repo.cas.json(measured)
        repo.db.write { c ->
            repo.attach(c, ctx.project, result.hash, "measurement", result)
            c.change("""INSERT OR IGNORE INTO experiments(project,cache_key,revision,proof,result)
                VALUES(?,?,?,?,?)""", ctx.project, key, measured.revision, measured.proof, result.hash)
            c.audit(ctx.project, "measurement", result.hash)
        }
        return measured
    }

    fun run(ctx: TaskContext, plan: ExperimentIR): JsonObject = repo.active {
        val base = repo.revision(ctx.project, plan.baseline)
        ensure(base.domain == "vlsi" && base.technology.manifest == Canonical.hash(TechnologyIR()), Code.UNSUPPORTED) {
            "Incompatible reference technology"
        }
        policy = VlsiPolicies.forRevision(base,Mode.RESEARCH)
        val spec = domain.intent(base)
        ensure(spec.build() == domain.circuit(base), Code.UNSUPPORTED) {
            "Uniform sizing cannot preserve custom terminal or device overrides"
        }
        val search = Search(spec, plan)
        val env = environment(ctx.token)
        val environmentId = Canonical.hash(env)
        val lastEnvironment = ctx.last?.get("environment")?.jsonPrimitive?.content
        ensure(lastEnvironment == null || lastEnvironment == environmentId, Code.CONFLICT) {
            "Tools changed during the experiment. Start a new experiment."
        }
        var count = 0
        var hits = 0
        while (true) {
            ctx.check()
            val intent = search.next() ?: break
            val key = Canonical.hash(listOf("eh-measure-1", environmentId, plan.baseline, Canonical.hash(intent)))
            if ("layout-drc" in policy.required && (intent.nWidth !in 3..10 || intent.pWidth !in 3..10)) {
                if (plan.sweep.isNotEmpty()) fail(Code.UNSUPPORTED,"Sweep point is outside physical sizing bounds")
                search.skipGeometry(intent)
                continue
            }
            val sample = cached(ctx.project,key,intent,base,ctx.token)?.also { hits++ } ?: measure(ctx,key,intent,base,count == 0)
            if (count == 0 && sample.metrics == null) fail(Code.VERIFICATION_FAILED, "Baseline failed independent checks",
                buildJsonObject { put("proof", sample.proof) })
            search.accept(sample)
            count++
            ctx.progress(1 + 97 * count / plan.budget, buildJsonObject {
                put("environment",environmentId)
                put("plan", Canonical.hash(plan))
                put("completed", count)
                put("lastProof", sample.proof)
                put("cacheHits", hits)
            })
        }
        val report = search.report(env)
        val blob = repo.cas.json(report)
        repo.cas.verify(blob)
        val selected = report.selected?.let { report.trials[it] }
        ctx.beforePublish()
        repo.db.write { c ->
            repo.attach(c, ctx.project, blob.hash, "experiment", blob)
            repo.memory.record(c, ctx.project, MemoryRecord(MemoryKind.OPTIMIZATION, "vlsi/${spec.gate.contractId}",
                base.technology.id, base.technology.version, Trust.OBSERVED, "${spec.gate.name} ${plan.objective} ${blob.hash.take(16)}",
                "Reference ${plan.baseline}, $count trials, ${report.pareto.size} Pareto points. " +
                    "Selected proof ${selected?.measurement?.proof ?: "none"}. ${report.stop}.", blob.hash,base.technology.manifest))
            c.audit(ctx.project, "experiment", blob.hash)
        }
        buildJsonObject {
            put("report",blob.hash)
            put("baseline",Canonical.codec.encodeToJsonElement(MeasuredDesign.serializer(),report.trials.first().measurement))
            put("trials",count)
            put("cacheHits",hits)
            put("stop",report.stop)
            put("feasible",selected != null)
            put("paretoIndices",JsonArray(report.pareto.map(::JsonPrimitive)))
            put("published",false)
            if (selected != null) put("selected",Canonical.codec.encodeToJsonElement(Trial.serializer(),selected))
        }
    }
}
