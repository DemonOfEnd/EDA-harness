package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.vlsi.*
import kotlinx.serialization.json.*

class ExperimentTools(private val gateway: Gateway) {
    private val maximum = gateway.options.maxCandidates
    private val bound = numberField(1, Int.MAX_VALUE)
    private val fields = mapOf(
        "revision" to digest,
        "idempotencyKey" to identifier,
        "objective" to enumField<Objective>(),
        "maxDelayPs" to bound,
        "maxPowerUw" to bound,
        "maxGateArea" to bound
    )
    private val width = numberField(1,10000)
    private val sample = objectField(mapOf("nWidth" to width, "pWidth" to width, "topology" to enumField<Topology>()),
        setOf("nWidth","pWidth"))

    fun tools(queue: (String, JsonObject) -> JsonElement) = listOf(
        Tool("optimize", "Queue a constrained PPA search on an immutable revision. The budget includes the baseline. Read task_status for the frontier.",
            listOf("revision","idempotencyKey"), fields + mapOf(
                "candidates" to numberField(2, maximum), "seed" to numberField(0,Int.MAX_VALUE),
                "patience" to numberField(1,maximum), "alternatives" to boolField()
            ), true) { queue("optimize",it) },
        Tool("experiment_run", "Queue a width and topology sweep against a pinned reference. Measurements remain detached from HEAD.",
            listOf("revision","idempotencyKey","points"), fields + mapOf("points" to listField(sample,1,maximum-1)),
            true) { queue("experiment_run",it) }
    )

    fun execute(ctx: TaskContext, args: JsonObject): JsonObject {
        fun optionalInt(key: String) = args[key]?.jsonPrimitive?.int
        val points = args["points"]?.jsonArray?.map { Canonical.parse<SweepPoint>(it.toString()) }.orEmpty()
        val budget = if (points.isEmpty()) args.int("candidates", minOf(5,maximum)) else points.size + 1
        ensure(budget <= maximum, Code.POLICY) { "Operator limit exceeded" }
        val plan = ExperimentIR(args.string("revision"), budget, args.int("seed",0),
            args.opt("objective")?.let(Objective::valueOf) ?: Objective.BALANCED,
            Bounds(optionalInt("maxDelayPs"),optionalInt("maxPowerUw"),optionalInt("maxGateArea")),
            args.int("patience",minOf(6,maximum)), args["alternatives"]?.jsonPrimitive?.boolean ?: true, points)
        val domain = VlsiDomain(gateway.repo, gateway.runner, gateway.options.electric, ctx.token)
        return Experiments(gateway.repo,gateway.runner,domain).run(ctx,plan)
    }
}
