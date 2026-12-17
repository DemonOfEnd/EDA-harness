package eh.thermal

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.math.abs

@Serializable
data class Conditions(val name: String, val ambientK: Double, val limitK: Double)

object ThermalPolicies : PolicySource {
    override fun forRevision(revision: Revision, mode: Mode): Policy {
        val base = forDomain(revision.domain,mode)
        return if (revision.artifacts.any { it.name == "worker.json" })
            base.copy(required=(base.required+listOf("worker-delivery","reference-solve")).distinct().sorted())
        else base
    }

    override fun forDomain(domain: String, mode: Mode): Policy {
        ensure(domain == "thermal",Code.UNSUPPORTED) { "Unsupported thermal domain" }
        val checks = mutableListOf("model","power-balance","temperature-limit")
        if (mode != Mode.QUICK) checks += "reference-solve"
        val corner = mode == Mode.RESEARCH || mode == Mode.SIGN_OFF
        if (corner) checks += "hot-corner"
        return Policy(mode,checks.sorted(),buildJsonObject {
            put("version","thermal-1")
            put("maxAbsoluteDeltaK",1e-6)
            put("absoluteBalanceW",1e-8)
            put("relativeBalance",1e-10)
            put("steadyStateOnly",true)
            if (corner) {
                put("extraAmbientK",5)
                put("powerScale",1.10)
                put("resistanceScale",1.10)
            }
        })
    }
}

class ThermalDomain(private val repo: Repository, private val registry: Registry, private val governor: Governor,
                    private val token: Cancellation) : Verifier {
    private val cas = repo.cas
    private val model = Model()
    private val backend = registry.list().singleOrNull { it.id == "thermal-steady" && it.available }
        ?: fail(Code.UNSUPPORTED,"Thermal service not installed")

    private inline fun <reified T> data(name: String, item: T, ir: String, native: Boolean = false) =
        Artifact(name,cas.json(item),"application/json",ir,native)

    fun network(rev: Revision): Network {
        ensure(rev.domain == "thermal",Code.UNSUPPORTED) { "Expected a thermal project" }
        return cas.decode(rev.artifact("network.json").blob)
    }
    fun solution(rev: Revision) = cas.decode<Solution>(rev.artifact("temperatures.json").blob)
    private fun conditions(input: Network) = Conditions(input.name,input.ambientK,input.limitK)

    fun create(project: String, parent: Revision?, request: Network, dispatch: ThermalDispatch? = null): Revision {
        ensure(parent == null || parent.domain == "thermal",Code.CONFLICT) { "Project domain is fixed" }
        val input = request.ordered()
        val native = data("network.json",input,"thermal-network",true)
        val tech = data("technology.json",model,"technology",true)
        val limit = data("constraints.json",conditions(input),"constraint")
        token.check()
        val remote = dispatch?.solve(input,backend)
        val receipt = remote?.second?.let { data("worker.json",it,"delivery",true) }
        val temperatures = if (remote != null) data("temperatures.json",remote.first,"temperatures")
        else governor.reserve(backend.resources,token) {
            val port = FilesPort(cas,token,listOf(native))
            val response = registry.invoke(backend.id,"solve",JsonObject(emptyMap()),port)
            val solved = port.file("temperatures.json")
            ensure(response["temperatures"]?.jsonPrimitive?.content == solved.blob.hash && port.written.size == 1,
                Code.ENGINE_ERROR) { "Thermal provider returned an inconsistent result" }
            solved
        }
        val output = cas.decode<Solution>(temperatures.blob)
        val vertices = mutableListOf(Vertex("top","module",input.name),Vertex("air","boundary","ambient",
            buildJsonObject { put("temperatureK",input.ambientK) }),Vertex("limit","constraint","temperature limit",
            buildJsonObject { put("limitK",input.limitK) }),Vertex("tech","technology",model.physics,
            buildJsonObject { put("sha256",tech.blob.hash) }))
        val edges = mutableListOf(Edge("top","uses","tech"),Edge("top","constrainedBy","limit"))
        for (n in input.nodes) {
            val id = "node/${n.id}"
            vertices += Vertex(id,"thermal-node",n.id,buildJsonObject {
                put("powerW",n.powerW)
                put("temperatureK",output.temperatureK.getValue(n.id))
                n.sinkKPerW?.let { put("sinkKPerW",it) }
            })
            edges += Edge("top","contains",id)
            edges += Edge(id,"constrainedBy","limit")
            if (n.sinkKPerW != null) edges += Edge(id,"conducts","air")
        }
        for ((i,link) in input.links.withIndex()) {
            val id = "link/$i"
            vertices += Vertex(id,"thermal-resistor","${link.a} / ${link.b}",buildJsonObject {
                put("resistanceKPerW",link.resistanceKPerW)
            })
            for (end in listOf(link.a,link.b)) {
                edges += Edge(id,"conducts","node/$end")
                edges += Edge("node/$end","conducts",id)
            }
        }
        val graph = cas.graph(Graph(vertices,edges))
        val transforms = listOf(
            Transformation(listOf(native.name),limit.name,"requirements","1",Fidelity.PROJECTION,
                listOf("validated thermal network"),listOf("component topology")),
            Transformation(listOfNotNull(native.name,tech.name,receipt?.name),temperatures.name,
                if (remote == null) "solve" else "worker-solve",backend.version,Fidelity.PROJECTION,
                listOf("positive resistances","every component anchored"),listOf("thermal topology and floating point rounding")),
            Transformation(listOf(native.name,limit.name,tech.name,temperatures.name),graph.name,"thermal-index","1",
                Fidelity.PROJECTION,listOf("solved temperatures"),listOf("artifact bytes")))
        return Revision(project,parent?.hash(),"thermal",Technology("thermal-lumped",model.version,tech.blob.hash),
            listOfNotNull(native,limit,tech,temperatures,graph,receipt).sortedBy { it.name },transforms)
    }

    override fun verify(candidate: Revision, policy: Policy): Evidence = governor.reserve(Resources(1,96,1,1),token) {
        token.check()
        ensure(policy == ThermalPolicies.forRevision(candidate,policy.mode),Code.POLICY) { "Unexpected thermal policy" }
        val input = network(candidate)
        val solved = solution(candidate)
        val temperatures = solved.temperatureK
        val checks = mutableListOf<Check>()
        fun test(name: String, ok: Boolean, summary: String, artifact: Artifact,
                 metrics: Map<String,Quantity> = emptyMap(), engine: String = "thermal-invariants") {
            checks += Check(name,if (ok) Outcome.PASS else Outcome.FAIL,engine,"1",policy.rules,
                if (ok) emptyList() else listOf(Diagnostic("THERMAL",summary,Severity.ERROR)),listOf(artifact),metrics,summary)
        }
        val ids = input.nodes.map { it.id }.toSet()
        val structure = input == input.ordered() && ids == temperatures.keys &&
            candidate.technology == Technology("thermal-lumped","1",Canonical.hash(model)) &&
            candidate.artifact("constraints.json").blob.hash == Canonical.hash(conditions(input)) &&
            temperatures.values.all { it >= input.ambientK-1e-8 }
        test("model",structure,if (structure) "All ${ids.size} nodes have an anchored solution in kelvin"
            else "Unknown node, technology, condition or nonphysical temperature",candidate.artifact("network.json"))
        if (structure) {
            if ("worker-delivery" in policy.required) {
                val file = candidate.artifact("worker.json")
                val receipt = cas.decode<WorkerReceipt>(file.blob)
                val ok = receipt.matches(input,candidate.artifact("temperatures.json").blob)
                test("worker-delivery",ok,if (ok) "Bound worker inputs and output to request ${receipt.request}"
                    else "Worker receipt mismatch",file)
            }
            val balance = ThermalReference.balance(input,solved)
            val tolerance = 1e-8 + balance.getValue("inputW") * 1e-10
            val balanced = maxOf(balance.getValue("netResidualW"),balance.getValue("maxResidualW")) <= tolerance
            test("power-balance",balanced,"Local and total power residuals must not exceed $tolerance W",
                data("balance.json",balance,"evidence"),balance.mapValues { Quantity(it.value,"W") })
            fun peak(name: String, values: Map<String,Double>, artifact: Artifact, engine: String) {
                val hottest = values.maxBy { it.value }
                val ok = hottest.value <= input.limitK
                test(name,ok,"Peak ${hottest.value} K at ${hottest.key}, limit ${input.limitK} K",artifact,
                    mapOf("peak" to Quantity(hottest.value,"K"),"margin" to Quantity(input.limitK-hottest.value,"K")),engine)
            }
            val independent = if ("reference-solve" in policy.required) ThermalReference.solve(input,false,token::check) else null
            val bound = temperatures.mapValues { (id,t) -> maxOf(t,independent?.getValue(id) ?: t) }
            peak("temperature-limit",bound,data("upper-bound.json",Solution(bound),"evidence"),"thermal-invariants")
            if (independent != null) {
                val reference = independent
                val difference = reference.maxOf { (id,t) -> abs(t-temperatures.getValue(id)) }
                test("reference-solve",difference <= 1e-6,
                    "DECIMAL128 reference maximum difference $difference K, reference peak ${reference.values.max()} K",
                    data("reference.json",Solution(reference),"evidence"),mapOf("maxDifference" to Quantity(difference,"K")),
                    "thermal-gauss")
            }
            if ("hot-corner" in policy.required) {
                val corner = ThermalReference.solve(input,true,token::check)
                peak("hot-corner",corner,data("hot.json",Solution(corner),"evidence"),"thermal-gauss")
            }
        } else policy.required.filter { it != "model" }.forEach { name ->
            checks += Check(name,Outcome.NOT_RUN,"thermal-invariants","1",policy.rules,
                listOf(Diagnostic("INVALID_MODEL","Cannot assess an inconsistent model",Severity.ERROR)))
        }
        Evidence(candidate.hash(),candidate.artifacts.associate { it.name to it.blob.hash },candidate.technology,
            policy,policy.hash(),checks.sortedBy { it.name })
    }
}
