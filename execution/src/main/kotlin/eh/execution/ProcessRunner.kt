package eh.execution

import eh.kernel.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.name

data class ProcessResult(val exit: Int, val log: String, val elapsedMs: Long, val cpuMs: Long?, val peakProcesses: Int)

/** Executables come from an operator-controlled search path, never from MCP or a design. */
class Tools(extra: List<Path> = emptyList()) {
    private val directories = (extra + System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .filter { it.isNotBlank() }.map { Path.of(it) }).filter { it.isAbsolute && Files.isDirectory(it) }.distinct()
    private val windows = System.getProperty("os.name").startsWith("Windows")
    val searchPath = directories.joinToString(File.pathSeparator) { it.toString() }
    val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
    fun find(name: String): Path? {
        key(name)
        return directories.asSequence().map { it.resolve(if (windows) "$name.exe" else name) }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
    }
}

class ProcessRunner(val governor: Governor, val tools: Tools) : AutoCloseable {
    private val processes = ConcurrentHashMap.newKeySet<Process>()
    private val closed = AtomicBoolean()
    private val versionCache = ConcurrentHashMap<String, String>()

    fun version(name: String, args: List<String>, token: Cancellation, dir: Path): String {
        val path = tools.find(name) ?: return "unavailable"
        return versionCache.computeIfAbsent("$path/${Files.getLastModifiedTime(path).toMillis()}") {
            // Packaged compiler launchers can run a shell and a path resolver even for -V.
            // Account for these descendants before launch, within the operator's process limit.
            val probe = Resources(memoryMiB = 96, diskMiB = 4, processes = minOf(6,governor.limits.processes))
            val r = run(path, args, dir, probe, token)
            val line = r.log.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() && it.any(Char::isDigit) }
            ensure(r.exit == 0 && line != null, Code.ENGINE_ERROR) { "Version probe failed for $name" }
            line!!.removePrefix("**").trim().take(200)
        }
    }

    private fun terminate(process: Process, observed: Set<ProcessHandle> = emptySet()) {
        val tree = observed + process.descendants().use { it.toList() }
        tree.filter { it.isAlive }.forEach { it.destroy() }
        process.destroy()
        runCatching { process.waitFor(200, TimeUnit.MILLISECONDS) }
        tree.filter { it.isAlive }.forEach { it.destroyForcibly() }
        if (process.isAlive) process.destroyForcibly()
        runCatching { process.waitFor(2, TimeUnit.SECONDS) }
    }

    private fun volume(dir: Path, budget: Long): Long {
        var bytes = 0L
        var entries = 0
        fun counted(): FileVisitResult {
            if (++entries > 100000) fail(Code.RESOURCE_LIMIT, "Worker file count exceeded")
            return FileVisitResult.CONTINUE
        }
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(path: Path, attrs: BasicFileAttributes) = counted()
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                ensure(attrs.isRegularFile && !attrs.isSymbolicLink, Code.POLICY) { "Unexpected link or special file in worker output" }
                ensure(attrs.size() in 0..(budget - bytes), Code.RESOURCE_LIMIT) { "Worker disk budget exceeded" }
                bytes += attrs.size()
                return counted()
            }
            override fun visitFileFailed(path: Path, exc: IOException): FileVisitResult {
                // Engines can delete their own short-lived scratch files between directory lookup and stat.
                if (path != dir && exc is NoSuchFileException) return counted()
                fail(Code.ENGINE_ERROR, "Worker directory could not be inspected")
            }
        })
        return bytes
    }

    /** The caller supplies only an adapter's fixed command grammar. There is no shell. */
    fun run(executable: Path, args: List<String>, dir: Path, resources: Resources, token: Cancellation,
            timeoutSeconds: Int = governor.limits.processSeconds): ProcessResult = governor.reserve(resources, token) {
        ensure(!closed.get(), Code.CANCELLED) { "Runner closed" }
        ensure(executable.isAbsolute && Files.isExecutable(executable), Code.UNSUPPORTED) { "Missing executable ${executable.name}" }
        val real = dir.toRealPath()
        ensure(real.startsWith(governor.root.toRealPath()) && real != governor.root.toRealPath(), Code.POLICY) { "Unsafe process directory" }
        ensure(timeoutSeconds in 1..governor.limits.processSeconds, Code.POLICY) { "Invalid subprocess timeout" }
        val deadlineMs = minOf(timeoutSeconds * 1000L, governor.limits.processTimeoutMillis)
        val builder = ProcessBuilder(listOf(executable.toString()) + args).directory(real.toFile()).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("PATH", tools.searchPath)
            for (name in listOf("HOME", "USERPROFILE", "TMP", "TEMP", "TMPDIR")) put(name, real.toString())
            put("LC_ALL", "C")
            put("LANG", "C")
            put("TZ", "UTC")
            put("PYTHONNOUSERSITE", "1")
            put("PYTHONDONTWRITEBYTECODE", "1")
            put("OMP_NUM_THREADS", resources.cpus.toString())
            put("OPENBLAS_NUM_THREADS", resources.cpus.toString())
            System.getenv("SystemRoot")?.let { put("SystemRoot", it) }
        }
        val started = System.nanoTime()
        fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val process = try { builder.start() } catch (_: IOException) {
            fail(Code.ENGINE_ERROR, "Could not start ${executable.name}")
        }
        processes.add(process)
        val observed = linkedSetOf<ProcessHandle>()
        val buffer = ByteArrayOutputStream()
        val readerFailure = AtomicReference<Throwable?>()
        var peak = 1
        var peakDisk = 0L
        val samples = mutableMapOf<Long,Long>()
        fun sample(handle: ProcessHandle) {
            handle.info().totalCpuDuration().ifPresent { cpu ->
                samples[handle.pid()] = maxOf(samples[handle.pid()] ?: 0L,cpu.toMillis())
            }
        }
        fun cpuTime() = samples.values.takeIf { it.isNotEmpty() }?.sum()
        val reader = thread(name = "eh-engine-output", isDaemon = true) {
            try {
                process.inputStream.use { input ->
                    val bytes = ByteArray(8192)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        ensure(buffer.size() + count <= governor.limits.outputBytes, Code.RESOURCE_LIMIT) { "Engine log limit exceeded" }
                        buffer.write(bytes, 0, count)
                    }
                }
            } catch (e: Throwable) { readerFailure.set(e) }
        }
        try {
            process.outputStream.close()
            var nextDiskCheck = 0L
            while (process.isAlive) {
                token.check()
                ensure(!closed.get(), Code.CANCELLED) { "Runner closed" }
                readerFailure.get()?.let { throw it }
                val now = elapsed()
                ensure(now < deadlineMs, Code.TIMEOUT) { "${executable.name} timed out" }
                observed.removeIf { !it.isAlive }
                process.descendants().use { descendants -> descendants.limit(resources.processes.toLong()).forEach { observed += it } }
                sample(process.toHandle())
                observed.forEach(::sample)
                peak = maxOf(peak, observed.size + 1)
                ensure(peak <= resources.processes, Code.RESOURCE_LIMIT) { "${executable.name} used $peak processes with ${resources.processes} reserved" }
                if (now >= nextDiskCheck) {
                    peakDisk = maxOf(peakDisk,volume(real,resources.diskMiB * MIB))
                    nextDiskCheck = now + 250
                }
                process.waitFor(minOf(40L, deadlineMs - now), TimeUnit.MILLISECONDS)
            }
            token.check()
            ensure(elapsed() <= deadlineMs, Code.TIMEOUT) { "Process deadline exceeded" }
            reader.join(2000)
            readerFailure.get()?.let { throw it }
            ensure(!reader.isAlive, Code.ENGINE_ERROR) { "Engine output still open after termination" }
            peakDisk = maxOf(peakDisk,volume(real,resources.diskMiB * MIB))
            sample(process.toHandle())
            ProcessResult(process.exitValue(), buffer.toString(Charsets.UTF_8), elapsed(), cpuTime(), peak)
        } catch (_: InterruptedException) {
            fail(Code.CANCELLED, "Process interrupted")
        } finally {
            if (process.isAlive || observed.any { it.isAlive }) terminate(process, observed)
            token.meter.process(elapsed(),buffer.size(),peak,peakDisk,cpuTime())
            process.inputStream.close()
            processes.remove(process)
        }
    }

    override fun close() {
        closed.set(true)
        processes.toList().forEach { terminate(it) }
    }
}
