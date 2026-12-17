package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import eh.thermal.*
import kotlinx.serialization.json.*

private fun decimalField(min: Double, max: Double) = Field(buildJsonObject {
    put("type","number")
    put("minimum",min)
    put("maximum",max)
}) { value ->
    value is JsonPrimitive && !value.isString && value.doubleOrNull?.let { it in min..max } == true
}

internal class ThermalTools(private val gateway: Gateway) {
    private val repo = gateway.repo
    private val registry = Registry.discover(emptyList())
    val providers = registry.list()
    private val transport = if (gateway.options.readOnly) null else gateway.options.transport()
    val canDelegate = transport != null
    init { ensure(providers.none { it.id == "electric" },Code.CONFLICT) { "Duplicate Electric backend" } }

    fun domain(token: Cancellation) = ThermalDomain(repo,registry,gateway.runner.governor,token)

    private val node = mapOf("id" to identifier,"powerW" to decimalField(0.0,10000.0))
    private val link = objectField(mapOf("a" to identifier,"b" to identifier,"resistanceKPerW" to decimalField(0.01,1000.0)),
        setOf("a","b","resistanceKPerW"))
    private val common = mapOf("delegate" to boolField(),"idempotencyKey" to identifier,"mode" to enumField<Mode>(),"ambientK" to decimalField(1.0,1000.0))
    fun tools(mutate: (String,JsonObject) -> JsonElement) = listOf(
        Tool("thermal_create","Build and independently verify a lumped steady-state thermal network. Use K, W and K/W. delegate requires task_submit and an operator-configured worker.",
            listOf("idempotencyKey","name","ambientK","limitK","nodes","links"),common+mapOf(
                "name" to identifier,"limitK" to decimalField(1.0,2000.0),
                "nodes" to listField(objectField(node + ("sinkKPerW" to decimalField(0.01,1000.0)),node.keys),1,64),
                "links" to listField(link,0,512)),true) { mutate("thermal_create",it) },
        Tool("thermal_patch","Change node powers or ambient temperature. Topology and the temperature limit stay fixed.",
            listOf("idempotencyKey","base"),common+mapOf("base" to digest,
                "powers" to listField(objectField(node,node.keys),1,64)),true) { mutate("thermal_patch",it) }
    )

    fun candidate(op: String, args: JsonObject, prior: Revision?, engine: ThermalDomain, task: TaskContext?): Revision {
        val network = if (op == "thermal_create") {
            ensure(prior == null,Code.CONFLICT) { "Thermal creation requires a new project" }
            Canonical.parse<Network>(Canonical.render(JsonObject(args - setOf("project","idempotencyKey","mode","delegate"))))
        } else {
            ensure(op == "thermal_patch" && prior != null,Code.CONFLICT) { "Missing thermal base" }
            val old = engine.network(prior!!)
            val changes = args["powers"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            val powers = changes.associate { it.string("id") to it.getValue("powerW").jsonPrimitive.double }
            ensure(powers.size == changes.size && old.nodes.map { it.id }.containsAll(powers.keys)) {
                "Duplicate or unknown power target"
            }
            old.copy(ambientK=args["ambientK"]?.jsonPrimitive?.double ?: old.ambientK,
                nodes=old.nodes.map { it.copy(powerW=powers[it.id] ?: it.powerW) }).also {
                ensure(it != old) { "Thermal patch makes no change" }
            }
        }
        val dispatch = if (args["delegate"]?.jsonPrimitive?.boolean == true) {
            ensure(transport != null && task != null,Code.POLICY) { "Worker dispatch requires explicit operator settings and task_submit" }
            ThermalDispatch(transport!!,task!!)
        } else null
        return engine.create(args.string("project"),prior,network,dispatch)
    }

    fun inspect(rev: Revision, args: JsonObject, token: Cancellation): JsonObject {
        val engine = domain(token)
        val network = engine.network(rev)
        val temperatures = engine.solution(rev)
        val offset = args.int("offset",0)
        val limit = args.int("limit",12)
        return buildJsonObject {
            put("domain",rev.domain)
            put("revision",rev.hash())
            put("name",network.name)
            put("ambientK",network.ambientK)
            put("limitK",network.limitK)
            put("nodeCount",network.nodes.size)
            put("linkCount",network.links.size)
            put("nodes",json(network.nodes.drop(offset).take(limit)))
            put("links",json(network.links.drop(offset).take(limit)))
            put("temperatureK",json(temperatures.temperatureK))
            put("artifacts",json(rev.artifacts))
        }
    }
}
