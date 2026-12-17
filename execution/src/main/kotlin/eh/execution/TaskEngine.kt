package eh.execution

import eh.kernel.*
import eh.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.Closeable
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
enum class TaskState { QUEUED, RUNNING, WAITING, RETRY, BLOCKED, SUCCEEDED, FAILED, CANCELLED }

@Serializable
data class Decision(
    val field: String, val question: String, val options: List<String>, val selected: String? = null
) {
    init {
        key(field)
        ensure(question.length in 1..512 && options.size in 2..32 && options.distinct().size == options.size &&
            (selected == null || selected in options)) { "Invalid decision request" }
        options.forEach(::key)
    }
}

@Serializable
data class Submission(
    val project: String, val idempotencyKey: String, val operation: String,
    val arguments: JsonObject, val base: String? = null,
    val dependencies: List<String> = emptyList(), val decision: Decision? = null, val retries: Int = 0
) {
    init {
        key(project)
        key(idempotencyKey)
        key(operation)
        base?.let(::validHash)
        dependencies.forEach(::validHash)
        ensure(retries in 0..5 && dependencies.size <= 64 && dependencies.distinct().size == dependencies.size &&
            decision?.selected == null && Canonical.render(arguments).toByteArray().size <= 131072) { "Invalid task parameters" }
    }
}

@Serializable
data class TaskInfo(
    val id: String, val project: String, val operation: String, val state: TaskState, val base: String?,
    val progress: Int, val attempt: Int, val retries: Int, val dependencies: List<String>,
    val decision: Decision?, val checkpoint: JsonObject?, val result: JsonObject?,
    val diagnostic: JsonObject?, val resources: JsonObject?, val created: Long, val updated: Long
)

class TaskContext internal constructor(
    val id: String, val project: String, val key: String, val base: String?, val last: JsonObject?,
    val token: Cancellation, private val persist: (Int, JsonObject?) -> Unit
) {
    @Volatile private var sealed = false
    @Synchronized fun cancel(): Boolean {
        if (sealed) return false
        token.cancel()
        return true
    }
    @Synchronized fun beforePublish() {
        token.check()
        sealed = true
    }
    fun check() { if (!sealed) token.check() }
    fun progress(percent: Int, checkpoint: JsonObject? = null) {
        check()
        ensure(percent in 0..99 && (checkpoint == null || Canonical.render(checkpoint).toByteArray().size <= 32768)) {
            "Task checkpoint exceeds limit"
        }
        persist(percent, checkpoint)
    }
}

fun interface TaskHandler {
    fun execute(ctx: TaskContext, operation: String, args: JsonObject): JsonObject
}

/** Dependency resolution, retry and state transitions are local. Decisions are persisted for an explicit next call. */
class TaskEngine(
    private val repo: Repository,
    private val governor: Governor,
    private val handler: TaskHandler,
    private val enabled: Boolean = true
) : Closeable {
    private val db = repo.db
    private val stopping = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inflight = ConcurrentHashMap<String, TaskContext>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val jobs = ConcurrentHashMap.newKeySet<Job>()
    private val dispatcher: Job?

    init {
        if (enabled) {
            db.write { c ->
                val now = System.currentTimeMillis()
                val count = c.change("UPDATE tasks SET state='QUEUED',ready_at=?,updated=? WHERE state='RUNNING'", now, now)
                if (count != 0) c.audit("system", "task-recovery", count.toString())
            }
            dispatcher = scope.launch { dispatch() }
        } else dispatcher = null
    }

    private fun get(c: Connection, project: String, id: String): TaskInfo {
        val dependencies = c.query("SELECT prerequisite FROM task_deps WHERE project=? AND task=? ORDER BY prerequisite",
            key(project), validHash(id)) { it.getString(1) }
        return c.one("SELECT * FROM tasks WHERE project=? AND id=?", project, id) { r ->
            fun obj(column: String) = r.getString(column)?.let { Canonical.parse<JsonObject>(it) }
            TaskInfo(id, project, r.getString("operation"), TaskState.valueOf(r.getString("state")), r.getString("base"),
                r.getInt("progress"), r.getInt("attempt"), r.getInt("retries"), dependencies,
                r.getString("decision")?.let { Canonical.parse<Decision>(it) }, obj("checkpoint"), obj("result"),
                obj("diagnostic"), obj("resources"), r.getLong("created"), r.getLong("updated"))
        } ?: fail(Code.NOT_FOUND, "Task not found in project")
    }

    fun status(project: String, id: String): TaskInfo = db.read { get(it, project, id) }

    fun list(project: String, limit: Int = 20): List<TaskInfo> = db.read { c ->
        ensure(limit in 1..100) { "Invalid task count" }
        c.query("SELECT id FROM tasks WHERE project=? ORDER BY created DESC,id LIMIT ?", key(project), limit) { it.getString(1) }
            .map { get(c, project, it) }
    }

    private fun addParents(c: Connection, project: String, id: String, dependencies: List<String>) {
        ensure(dependencies.size <= 64) { "Too many dependencies" }
        for (dep in dependencies) {
            validHash(dep)
            ensure(dep != id && c.value("SELECT 1 FROM tasks WHERE id=? AND project=?", dep, project) != null) {
                "Dependencies must be distinct tasks of the same project"
            }
            val cycle = c.value("""WITH RECURSIVE chain(id) AS (
                SELECT ? UNION SELECT d.prerequisite FROM task_deps d JOIN chain x ON x.id=d.task
                ) SELECT 1 FROM chain WHERE id=? LIMIT 1""", dep, id)
            ensure(cycle == null, Code.CONFLICT) { "Dependency cycle" }
            c.change("INSERT OR IGNORE INTO task_deps VALUES(?,?,?)", project, id, dep)
        }
        ensure(c.value("SELECT count(*) FROM task_deps WHERE task=?", id)!!.toInt() <= 64) { "Too many prerequisites" }
    }

    fun submit(input: Submission): TaskInfo {
        ensure(enabled && !stopping.get(), Code.POLICY) { "Task engine unavailable" }
        val project = input.project
        val id = Canonical.hash(listOf("eh-task-1", project, input.idempotencyKey))
        val hash = Canonical.hash(input.copy(dependencies = input.dependencies.sorted()))
        val task = db.write { c ->
            val old = c.value("SELECT request FROM tasks WHERE id=?", id)
            if (old != null) {
                ensure(old == hash, Code.CONFLICT) { "Task key reused with different input" }
                return@write get(c, project, id)
            }
            ensure(c.value("SELECT 1 FROM projects WHERE id=?", project) != null, Code.NOT_FOUND) { "Open project first" }
            val now = System.currentTimeMillis()
            val state = if (input.decision == null) TaskState.QUEUED else TaskState.WAITING
            c.change("""INSERT INTO tasks(id,project,token,request,operation,args,base,state,retries,ready_at,created,updated,decision)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""", id, project, input.idempotencyKey, hash, input.operation,
                Canonical.render(input.arguments), input.base, state.name, input.retries, now, now, now,
                input.decision?.let { Canonical.text(it) })
            addParents(c, project, id, input.dependencies)
            c.audit(project, "task-submit", id)
            get(c, project, id)
        }
        wake.trySend(Unit)
        return task
    }

    fun resume(project: String, id: String, choice: String? = null, add: List<String> = emptyList()): TaskInfo {
        ensure(enabled, Code.POLICY) { "Read-only task engine" }
        val task = db.write { c ->
            val old = get(c, project, id)
            ensure(old.state in setOf(TaskState.WAITING, TaskState.QUEUED, TaskState.RETRY, TaskState.BLOCKED)) {
                "Task cannot be resumed from ${old.state}"
            }
            val dec = old.decision
            ensure(choice == null || (dec != null && choice in dec.options && dec.selected == null)) { "Invalid decision" }
            ensure(choice != null || add.isNotEmpty() || old.state == TaskState.BLOCKED) { "No pending change" }
            addParents(c, project, id, add)
            val chosen = if (choice == null) dec else dec!!.copy(selected = choice)
            val state = if (chosen != null && chosen.selected == null) "WAITING" else "QUEUED"
            val now = System.currentTimeMillis()
            c.change("UPDATE tasks SET decision=?,state=?,diagnostic=NULL,ready_at=?,updated=? WHERE id=?",
                chosen?.let { Canonical.text(it) }, state, now, now, id)
            c.audit(project, "task-resume", id)
            get(c, project, id)
        }
        wake.trySend(Unit)
        return task
    }

    fun cancel(project: String, id: String): TaskInfo {
        ensure(enabled, Code.POLICY) { "Read-only task engine" }
        val result = db.write { c ->
            val old = get(c, project, id)
            if (old.state in setOf(TaskState.CANCELLED, TaskState.SUCCEEDED, TaskState.FAILED)) return@write old
            ensure(inflight[id]?.cancel() != false, Code.CONFLICT) { "Commit already started" }
            c.change("UPDATE tasks SET state='CANCELLED',updated=?,diagnostic=? WHERE id=?", System.currentTimeMillis(),
                """{"code":"CANCELLED","message":"Cancelled by client"}""", id)
            c.audit(project, "task-cancel", id)
            get(c, project, id)
        }
        wake.trySend(Unit)
        return result
    }

    private data class Work(val task: TaskInfo, val token: String, val args: JsonObject)

    private fun claim(): Work? = db.write { c ->
        val now = System.currentTimeMillis()
        do {
            val changed = c.change("""UPDATE tasks SET state='BLOCKED',updated=?,diagnostic=?
                WHERE state IN ('QUEUED','RETRY') AND EXISTS (
                SELECT 1 FROM task_deps d JOIN tasks t ON d.prerequisite=t.id
                WHERE d.task=tasks.id AND t.state IN ('FAILED','CANCELLED','BLOCKED'))""",
                now, """{"code":"PRECONDITION","message":"A prerequisite did not succeed"}""")
        } while (changed > 0)
        val ready = c.one("""SELECT project,id,token,args FROM tasks WHERE state IN ('QUEUED','RETRY') AND ready_at<=?
            AND NOT EXISTS (SELECT 1 FROM task_deps d JOIN tasks t ON d.prerequisite=t.id
            WHERE d.task=tasks.id AND t.state!='SUCCEEDED')
            ORDER BY ready_at,created,id LIMIT 1""", now) {
            listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4))
        } ?: return@write null
        val (project, id, token, body) = ready
        c.change("UPDATE tasks SET state='RUNNING',attempt=attempt+1,started=?,updated=?,diagnostic=NULL WHERE id=?", now, now, id)
        val info = get(c, project, id)
        val args = Canonical.parse<JsonObject>(body).toMutableMap()
        info.decision?.let { args[it.field] = JsonPrimitive(checkNotNull(it.selected)) }
        c.audit(project, "task-start", id)
        Work(info, token, JsonObject(args))
    }

    private suspend fun dispatch() {
        while (!stopping.get()) {
            try {
                while (!stopping.get() && jobs.size < governor.parallelism) {
                    val work = claim() ?: break
                    val job = scope.launch(start = CoroutineStart.LAZY) { execute(work) }
                    jobs += job
                    job.invokeOnCompletion { jobs -= job; wake.trySend(Unit) }
                    job.start()
                }
                withTimeoutOrNull(1500) { wake.receive() }
            } catch (e: CancellationException) {
                break
            } catch (e: Exception) {
                System.err.println("engineering-harness scheduler ${e.javaClass.simpleName}")
                delay(1000)
            }
        }
    }

    private fun execute(work: Work) {
        val t = work.task
        val token = Cancellation(governor.limits.taskSeconds) { stopping.get() }
        val ctx = TaskContext(t.id, t.project, work.token, t.base, t.checkpoint, token) { progress, checkpoint ->
            db.write { c ->
                c.change("""UPDATE tasks SET progress=max(progress,?),checkpoint=coalesce(?,checkpoint),updated=?
                    WHERE id=? AND state='RUNNING'""", progress, checkpoint?.let { Canonical.render(it) },
                    System.currentTimeMillis(), t.id)
            }
        }
        inflight[t.id] = ctx
        try {
            if (status(t.project, t.id).state != TaskState.RUNNING) return
            val result = repo.active { handler.execute(ctx, t.operation, work.args) }
            ctx.check()
            ensure(Canonical.render(result).toByteArray().size <= 131072, Code.RESOURCE_LIMIT) { "Return a reference for large task results" }
            finish(t, token, TaskState.SUCCEEDED, result, null)
        } catch (e: Exception) {
            val problem = (e as? HarnessFailure) ?: HarnessFailure(Code.INTERNAL, "Task failed in ${e.javaClass.simpleName}")
            val retry = problem.code in setOf(Code.BUSY, Code.TIMEOUT, Code.ENGINE_ERROR) && t.attempt <= t.retries
            val outcome = when {
                stopping.get() -> TaskState.QUEUED
                retry -> TaskState.RETRY
                problem.code == Code.CANCELLED -> TaskState.CANCELLED
                else -> TaskState.FAILED
            }
            val diagnostic = buildJsonObject {
                put("code", problem.code.name)
                put("message", problem.message.take(1024))
                problem.details?.let { put("details", it) }
            }
            finish(t, token, outcome, null, diagnostic)
        } finally { inflight.remove(t.id) }
    }

    private fun finish(t: TaskInfo, token: Cancellation, state: TaskState, result: JsonObject?, diagnostic: JsonObject?) {
        val now = System.currentTimeMillis()
        val ready = now + if (state == TaskState.RETRY) 250L * (1 shl minOf(t.attempt, 6)) else 0
        val usage = buildJsonObject {
            put("wallMs", token.elapsedMillis())
            put("budgetSeconds", governor.limits.taskSeconds)
            put("attempt", t.attempt)
            token.meter.snapshot().forEach { (k,v) -> put(k,v) }
        }
        db.write { c ->
            val updated = c.change("""UPDATE tasks SET state=?,result=?,diagnostic=?,updated=?,ready_at=?,resources=?,
                progress=CASE WHEN ?='SUCCEEDED' THEN 100 ELSE progress END WHERE id=? AND state='RUNNING'""", state.name,
                result?.let { Canonical.render(it) }, diagnostic?.let { Canonical.render(it) }, now, ready, Canonical.render(usage), state.name, t.id)
            if (updated == 1) c.audit(t.project, "task-${state.name.lowercase()}", t.id)
            else c.change("UPDATE tasks SET resources=? WHERE id=? AND state='CANCELLED' AND attempt=?",
                Canonical.render(usage),t.id,t.attempt)
        }
    }

    override fun close() {
        stopping.set(true)
        wake.trySend(Unit)
        runBlocking {
            dispatcher?.join()
            inflight.values.forEach { it.cancel() }
            jobs.toList().joinAll()
        }
        scope.cancel()
        wake.close()
    }
}
