package eh.execution

import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TaskEngineTest {
    @TempDir lateinit var root: Path
    private val limits = Limits(2, 1024, 256, 8, 60, 30)
    private fun repo() = Repository(root, 128 * MIB, PolicySource { _, m -> Policy(m, listOf("nonempty")) }).also { it.open("p") }
    private fun request(token: String, parents: List<String> = emptyList(), choice: Boolean = false, retries: Int = 0) =
        Submission("p", token, "compute", buildJsonObject {}, dependencies = parents, retries = retries,
            decision = if (choice) Decision("variant", "Select variant", listOf("a", "b")) else null)

    private fun TaskEngine.await(id: String, expected: TaskState): TaskInfo {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (System.nanoTime() < deadline) {
            val state = status("p",id)
            if (state.state == expected) return state
            Thread.sleep(25)
        }
        throw AssertionError("Expected $expected but saw ${status("p", id)}")
    }

    @Test fun decisionSurvivesRestartAndOrdersDag() {
        val events = mutableListOf<String>()
        val handler = TaskHandler { ctx, _, args ->
            ctx.progress(25, buildJsonObject { put("step","check") })
            if (ctx.key == "one") assertEquals("b", args["variant"]!!.jsonPrimitive.content)
            synchronized(events) { events.add(ctx.key) }
            buildJsonObject { put("computed", true) }
        }
        val governor = Governor(root, limits)
        lateinit var one: TaskInfo
        lateinit var two: TaskInfo
        repo().use { r ->
            TaskEngine(r, governor, handler).use { engine ->
                one = engine.submit(request("one", choice = true))
                two = engine.submit(request("two", listOf(one.id)))
                assertEquals(TaskState.WAITING, one.state)
                assertEquals(one.id, engine.submit(request("one", choice = true)).id)
                assertThrows(HarnessFailure::class.java) { engine.submit(request("one")) }
                assertThrows(HarnessFailure::class.java) { engine.resume("p", one.id, add = listOf(two.id)) }
                assertThrows(HarnessFailure::class.java) { engine.resume("p", one.id, "unlisted") }
                assertEquals(TaskState.QUEUED, engine.status("p", two.id).state)
            }
        }
        repo().use { r ->
            TaskEngine(r, governor, handler).use { engine ->
                engine.resume("p", one.id, "b")
                val result = engine.await(two.id, TaskState.SUCCEEDED)
                assertEquals(listOf("one", "two"), events)
                assertEquals(100, result.progress)
                assertEquals("check", result.checkpoint!!["step"]!!.jsonPrimitive.content)
                assertEquals(1, result.attempt)
                assertThrows(HarnessFailure::class.java) { engine.status("other", one.id) }
            }
        }
    }

    @Test fun retryCancellationAndDynamicDependencies() {
        repo().use { r ->
            val attempts = AtomicInteger()
            TaskEngine(r, Governor(root, limits), TaskHandler { ctx, _, _ ->
                if (ctx.key == "retry" && attempts.incrementAndGet() == 1) fail(Code.BUSY, "Transient")
                if (ctx.key == "cancel") while (true) { ctx.check(); Thread.sleep(10) }
                if (ctx.key == "permanent") fail(Code.INVALID_INPUT, "Unexpected input")
                buildJsonObject { put("ok", true) }
            }).use { engine ->
                val retry = engine.submit(request("retry", retries = 1))
                val deferred = engine.submit(request("deferred", choice = true))
                engine.resume("p", deferred.id, "a", listOf(retry.id))
                assertEquals(2, engine.await(retry.id, TaskState.SUCCEEDED).attempt)
                assertEquals(listOf(retry.id), engine.await(deferred.id, TaskState.SUCCEEDED).dependencies)
                val cancel = engine.submit(request("cancel"))
                engine.await(cancel.id, TaskState.RUNNING)
                val dependent = engine.submit(request("dependent", listOf(cancel.id)))
                assertEquals(TaskState.CANCELLED, engine.cancel("p", cancel.id).state)
                engine.await(dependent.id, TaskState.BLOCKED)
                val bad = engine.submit(request("permanent", retries = 3))
                assertEquals(1, engine.await(bad.id, TaskState.FAILED).attempt)
            }
        }
    }

    @Test fun shutdownCheckpointsInterruptedWork() {
        val checkpointed = CountDownLatch(1)
        lateinit var task: TaskInfo
        repo().use { r ->
            TaskEngine(r, Governor(root, limits), TaskHandler { ctx, _, _ ->
                ctx.progress(37, buildJsonObject { put("item",7) })
                checkpointed.countDown()
                while (checkpointed.count == 0L) { ctx.check(); Thread.sleep(25) }
                buildJsonObject {}
            }).use { engine ->
                task = engine.submit(request("resume"))
                assertTrue(checkpointed.await(10, TimeUnit.SECONDS))
            }
        }
        repo().use { r ->
            TaskEngine(r, Governor(root, limits), TaskHandler { ctx, _, _ ->
                buildJsonObject { put("from",ctx.last!!["item"]!!.jsonPrimitive.int) }
            }).use { engine ->
                val info = engine.await(task.id, TaskState.SUCCEEDED)
                assertEquals(2, info.attempt)
                assertEquals(7, info.result!!["from"]!!.jsonPrimitive.int)
            }
        }
    }

    @Test fun independentBranchesCanOverlapAndJoinAfterBoth() {
        val governor = Governor(root,limits)
        val admitted = minOf(governor.parallelism,2)
        val ready = CountDownLatch(admitted)
        val release = CountDownLatch(1)
        val complete = AtomicInteger()
        val concurrent = AtomicInteger()
        val peak = AtomicInteger()
        repo().use { r ->
            TaskEngine(r,governor,TaskHandler { ctx,_,_ ->
                governor.reserve(Resources(1,8,2),ctx.token) {
                    if (ctx.key == "join") {
                        ensure(complete.get() == 2,Code.INTEGRITY) { "Join executed early" }
                    } else {
                        peak.accumulateAndGet(concurrent.incrementAndGet(),::maxOf)
                        ready.countDown()
                        ensure(release.await(15,TimeUnit.SECONDS)) { "No permission to finish" }
                        concurrent.decrementAndGet()
                        complete.incrementAndGet()
                    }
                    buildJsonObject { put("completed",complete.get()) }
                }
            }).use { engine ->
                val first = engine.submit(request("first"))
                val second = engine.submit(request("second"))
                val join = engine.submit(request("join",listOf(first.id,second.id)))
                try {
                    assertTrue(ready.await(10,TimeUnit.SECONDS))
                    assertEquals(TaskState.QUEUED,engine.status("p",join.id).state)
                    assertEquals(admitted,peak.get())
                    assertEquals(admitted.toLong(),governor.reserved.cpus)
                } finally { release.countDown() }
                val done = engine.await(join.id,TaskState.SUCCEEDED)
                assertEquals(2,done.result!!.getValue("completed").jsonPrimitive.int)
                val usage = engine.status("p",first.id).resources!!
                assertEquals(1,usage.getValue("reservations").jsonPrimitive.int)
                assertEquals(8,usage.getValue("largestMemoryReservationMiB").jsonPrimitive.int)
                assertEquals(Usage(0,0,0,0),governor.reserved)
                println("Concurrent task peak = ${peak.get()}, configured concurrency = $admitted")
            }
        }
    }

    @Test fun cancellationStopsWorkerDescendantsAndKeepsAccounting() {
        val governor = Governor(root,limits)
        val tools = Tools()
        val cp = Path.of(ProcessProbe::class.java.protectionDomain.codeSource.location.toURI()).toString() +
            java.io.File.pathSeparator + Path.of(kotlin.Unit::class.java.protectionDomain.codeSource.location.toURI())
        val dir = Files.createDirectory(root.resolve("children"))
        fun until(condition: () -> Boolean) {
            val end = System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
            while (!condition() && System.nanoTime() < end) Thread.sleep(25)
            assertTrue(condition())
        }
        repo().use { r ->
            ProcessRunner(governor,tools).use { runner ->
                TaskEngine(r,governor, TaskHandler { ctx,_,_ ->
                    runner.run(tools.java,listOf("-Xmx48m","-cp",cp,ProcessProbe::class.java.name,"tree"),
                        dir,Resources(1,192,8,2),ctx.token)
                    buildJsonObject { put("unexpected",true) }
                }).use { engine ->
                    val task = engine.submit(request("tree"))
                    val tracking = dir.resolve("ready")
                    until { Files.isRegularFile(tracking) }
                    val children = Files.readAllLines(dir.resolve("pids")).map { ProcessHandle.of(it.toLong()).orElseThrow() }
                    assertEquals(2,children.size)
                    assertTrue(children.all { it.isAlive })
                    Thread.sleep(200)
                    assertEquals(TaskState.CANCELLED,engine.cancel("p",task.id).state)
                    until { children.none { it.isAlive } && engine.status("p",task.id).resources != null }
                    val info = engine.status("p",task.id)
                    assertEquals(TaskState.CANCELLED,info.state)
                    assertNull(info.result)
                    val meter = info.resources!!
                    assertEquals(1,meter.getValue("workerCommands").jsonPrimitive.int)
                    assertEquals(2,meter.getValue("observedPeakProcessTree").jsonPrimitive.int)
                    assertTrue(meter.getValue("reservedCoreMs").jsonPrimitive.long>0)
                    assertEquals(Usage(0,0,0,0),governor.reserved)
                }
            }
        }
    }

    @Test fun adaptiveProcessLimitFitsOneMultiProcessTool() {
        val hardware = Hardware(1,6144,4096,102400,emptyList(),"none","test","generic")
        val small = Limits.adaptive(hardware)
        assertEquals(1,small.cpus)
        assertEquals(8,small.processes)
        assertEquals(1,small.copy(processes=1).processes)
        assertEquals(32,Limits.adaptive(hardware.copy(processors=16)).processes)
    }

    @Test fun reservationsAndLimits() {
        val gov = Governor(root, limits)
        assertThrows(HarnessFailure::class.java) { limits.copy(strictOsLimits = true) }
        assertEquals(30000L, limits.processTimeoutMillis)
        assertEquals(50L, limits.copy(processMillis = 50).processTimeoutMillis)
        for (invalid in listOf(0L, -1L, 30001L, Long.MAX_VALUE)) {
            assertEquals(Code.INVALID_INPUT, assertThrows(HarnessFailure::class.java) {
                limits.copy(processMillis = invalid)
            }.code)
        }
        assertThrows(HarnessFailure::class.java) { gov.reserve(Resources(3,64,16,1), Cancellation(10)) {} }
        assertThrows(HarnessFailure::class.java) { gov.reserve(Resources(1,2048,16,1), Cancellation(10)) {} }
        val cancelled = Cancellation(1)
        cancelled.cancel()
        assertThrows(HarnessFailure::class.java) { gov.reserve(Resources(1, 16, 1, 1), cancelled) {} }
        assertEquals(Usage(0,0,0,0), gov.reserved)
    }

    @Test fun versionProbeCountsItsLauncherAndChildren() {
        val tools = Tools(listOf(Path.of(System.getProperty("java.home"),"bin")))
        val cp = listOf(ProcessProbe::class.java,kotlin.Unit::class.java).joinToString(java.io.File.pathSeparator) {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
        val command = listOf("-Xmx48m","-cp",cp,ProcessProbe::class.java.name,"version")
        val dir = Files.createDirectory(root.resolve("probe"))
        for (limit in listOf(3,2)) {
            val gov = Governor(root,limits.copy(processes=limit))
            ProcessRunner(gov,tools).use { runner ->
                fun probe() = runner.version("java",command,Cancellation(25),dir)
                if (limit == 3) assertEquals("Probe 1.0",probe())
                else assertEquals(Code.RESOURCE_LIMIT,assertThrows(HarnessFailure::class.java) { probe() }.code)
                assertEquals(Usage(0,0,0,0),gov.reserved)
            }
        }
    }

    @Test fun timeoutsLogsAndSanitizedEnvironment() {
        val gov = Governor(root, limits.copy(outputBytes = 2048))
        val tools = Tools()
        val cp = Path.of(ProcessProbe::class.java.protectionDomain.codeSource.location.toURI()).toString() +
            java.io.File.pathSeparator + Path.of(kotlin.Unit::class.java.protectionDomain.codeSource.location.toURI())
        ProcessRunner(gov, tools).use { runner ->
            val dir = Files.createDirectory(root.resolve("worker"))
            fun run(op: String, timeout: Int = 15) = runner.run(tools.java,
                listOf("-cp", cp, ProcessProbe::class.java.name, op), dir, Resources(1,128,16,1), Cancellation(25), timeout)
            val echo = run("environment")
            assertEquals(0, echo.exit)
            assertEquals("clean", echo.log.trim())
            assertEquals(Code.TIMEOUT, assertThrows(HarnessFailure::class.java) { run("delay",1) }.code)
            assertEquals(Code.RESOURCE_LIMIT, assertThrows(HarnessFailure::class.java) { run("flood") }.code)
            assertEquals(Code.RESOURCE_LIMIT, assertThrows(HarnessFailure::class.java) { run("volume") }.code)
            Files.delete(dir.resolve("too-large.bin"))
            if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
                assertEquals(Code.POLICY, assertThrows(HarnessFailure::class.java) { run("link") }.code)
                Files.delete(dir.resolve("unexpected-link"))
            }
            assertEquals(Usage(0,0,0,0), gov.reserved)
        }
    }
}

object ProcessProbe {
    @JvmStatic fun main(args: Array<String>) {
        when (args.single()) {
            "environment" -> {
                check(System.getenv().keys.none { it in setOf("JAVA_HOME","GRADLE_USER_HOME","SSH_AUTH_SOCK","OPENAI_API_KEY") })
                check(System.getenv("HOME") == Path.of("").toRealPath().toString())
                println("clean")
            }
            "version" -> {
                val children = mutableListOf<Process>()
                try {
                    repeat(2) {
                        children += ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                            "-Xmx32m","-cp",System.getProperty("java.class.path"),ProcessProbe::class.java.name,"resolver").start()
                    }
                    children.forEach { check(it.waitFor(15,TimeUnit.SECONDS) && it.exitValue() == 0) }
                    println("Probe 1.0")
                } finally { children.forEach { it.destroyForcibly() } }
            }
            "resolver" -> Thread.sleep(800)
            "tree" -> {
                val child = ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-Xmx48m","-cp",System.getProperty("java.class.path"),ProcessProbe::class.java.name,"delay").start()
                try {
                    Files.write(Path.of("pids"),listOf(ProcessHandle.current().pid().toString(),child.pid().toString()))
                    Files.createFile(Path.of("ready"))
                    child.waitFor(25,TimeUnit.SECONDS)
                } finally { child.destroyForcibly() }
            }
            "delay" -> Thread.sleep(30000)
            "flood" -> print("x".repeat(262144))
            "volume" -> java.io.RandomAccessFile("too-large.bin","rw").use { it.setLength(16*MIB+1) }
            "link" -> Files.createSymbolicLink(Path.of("unexpected-link"),Path.of("missing"))
        }
    }
}
