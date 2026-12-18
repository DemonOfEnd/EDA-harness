package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.vlsi.*
import kotlinx.serialization.json.*

private val mutationOps = setOf("design_create", "design_patch", "design_import", "revision_restore","thermal_create","thermal_patch")
private val checks = setOf("verify", "simulate")

class TaskTools(
    gateway: Gateway,
    catalogue: List<Tool>,
    execute: (TaskContext, String, JsonObject) -> JsonObject
) : AutoCloseable {
    private val experiments = ExperimentTools(gateway)
    private val benchmarks = Benchmarks(gateway)
    private val queued = experiments.tools(::enqueue) + benchmarks.tools(::enqueue)
    private val operations = (catalogue + queued).filter { it.name in mutationOps + checks + setOf("optimize","experiment_run","benchmark_run") }
        .associateBy { it.name }
    // A shared argument name may have different domain constraints. Preserve every variant
    // for discovery, then validate the selected operation exactly before inserting a task.
    private val params = operations.values.flatMap { it.fieldMap.entries }
        .filterNot { it.key == "project" || it.key == "idempotencyKey" }
        .groupBy({ it.key },{ it.value }).mapValues { (_, variants) ->
            val distinct = variants.distinctBy { it.schema }
            distinct.singleOrNull() ?: Field(buildJsonObject {
                put("anyOf",JsonArray(distinct.map { it.schema }))
            }) { value -> distinct.any { it.validate(value) } }
        }
    private val runner = TaskEngine(gateway.repo, gateway.runner.governor, TaskHandler { ctx, name, input ->
        val arguments = buildJsonObject {
            put("project", ctx.project)
            if ("idempotencyKey" in operations.getValue(name).fieldMap) put("idempotencyKey", "task-${ctx.id}")
            input.forEach { (k,v) -> put(k,v) }
        }
        ensure(operations.getValue(name).input.validate(arguments)) { "Task violates operation schema" }
        if (ctx.last == null) ctx.progress(1, buildJsonObject { put("stage","validated") })
        val result = when (name) {
            "optimize", "experiment_run" -> experiments.execute(ctx,arguments)
            "benchmark_run" -> benchmarks.run(ctx,arguments)
            else -> execute(ctx, name, arguments)
        }
        if ((name in checks || name == "benchmark_run") && result["accepted"]?.jsonPrimitive?.boolean != true) {
            fail(Code.VERIFICATION_FAILED, "Required checks did not pass", result)
        }
        result
    }, !gateway.options.readOnly)

    private fun submit(a: JsonObject): JsonElement {
        val op = a.string("operation")
        val params = a.getValue("arguments").jsonObject
        val choice = a["chooseGate"]?.jsonArray?.map { it.jsonPrimitive.content }
        val decision = choice?.let {
            ensure(op == "design_create" && "gate" !in params) { "Gate decision is only for a new design without a gate" }
            Decision("gate", "Choose the required Boolean function before synthesis.", it)
        }
        val probe = buildJsonObject {
            put("project", a.string("project"))
            if ("idempotencyKey" in operations.getValue(op).fieldMap) put("idempotencyKey", a.string("idempotencyKey"))
            decision?.let { put(it.field, it.options.first()) }
            params.forEach { (k,v) -> put(k,v) }
        }
        ensure(operations.getValue(op).input.validate(probe)) { "Incorrect arguments for $op" }
        if (op in checks + setOf("optimize","experiment_run")) ensure("revision" in params) { "Pin the task revision explicitly" }
        val base = params.opt("base") ?: params.opt("revision")
        return json(runner.submit(Submission(a.string("project"), a.string("idempotencyKey"), op, params, base,
            a["dependencies"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(), decision, a.int("retries",0))))
    }

    private fun enqueue(name: String, args: JsonObject) = submit(buildJsonObject {
        put("project",args.string("project"))
        put("idempotencyKey",args.string("idempotencyKey"))
        put("operation",name)
        put("arguments",JsonObject(args - setOf("project","idempotencyKey")))
    })

    val tools = queued + listOf(
        Tool("task_submit", "Queue a validated operation with optional prerequisites. Pin revision for checks. chooseGate defers a design decision.",
            listOf("operation","arguments","idempotencyKey"), mapOf(
                "operation" to textField(options = operations.keys.sorted()),
                "arguments" to objectField(params, emptySet()),
                "idempotencyKey" to identifier,
                "dependencies" to listField(digest, 0, 64),
                "chooseGate" to listField(enumField<Gate>(), 2, Gate.entries.size),
                "retries" to numberField(0,5)
            ), true, action = ::submit),
        Tool("task_status", "Read one task, or list recent tasks with progress, evidence and pending decisions.",
            emptyList(), mapOf("task" to digest, "limit" to numberField(1,20))) { a ->
            val project = a.string("project")
            ensure("task" !in a || "limit" !in a) { "Limit applies only to task lists" }
            a.opt("task")?.let { json(runner.status(project,it)) } ?: json(runner.list(project,a.int("limit",5)))
        },
        Tool("task_cancel", "Cancel a queued or running task and signal its workers. Atomic publication cannot be interrupted.",
            listOf("task"), mapOf("task" to digest), true) {
            json(runner.cancel(it.string("project"), it.string("task")))
        },
        Tool("task_resume", "Answer a saved decision or add prerequisites to a waiting task. Cycles are rejected.",
            listOf("task"), mapOf("task" to digest, "choice" to identifier, "addDependencies" to listField(digest,1,64)), true) { a ->
            json(runner.resume(a.string("project"), a.string("task"), a.opt("choice"),
                a["addDependencies"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()))
        }
    )
    override fun close() = runner.close()
}
