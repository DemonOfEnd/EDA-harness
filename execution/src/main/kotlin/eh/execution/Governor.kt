package eh.execution

import com.sun.management.OperatingSystemMXBean
import eh.kernel.*
import kotlinx.serialization.Serializable
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min

const val MIB = 1024L * 1024

@Serializable
data class Hardware(
    val processors: Int, val memoryMiB: Long, val freeMemoryMiB: Long, val diskMiB: Long,
    val gpu: List<String>, val gpuProbe: String, val platform: String, val architecture: String
) {
    companion object {
        fun discover(root: Path): Hardware {
            val os = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
            val runtime = Runtime.getRuntime()
            val sys = Path.of("/sys/class/drm")
            val gpu = mutableListOf<String>()
            val probe = if (Files.isDirectory(sys)) {
                runCatching {
                    Files.newDirectoryStream(sys).use { files ->
                        files.filter { it.fileName.toString().matches(Regex("card[0-9]+")) }.forEach { card ->
                            val vendor = Files.readString(card.resolve("device/vendor")).trim()
                            val device = Files.readString(card.resolve("device/device")).trim()
                            gpu.add("PCI $vendor:$device")
                        }
                    }
                }.fold({ "linux-drm" }, { "partial" })
            } else "unavailable"
            return Hardware(runtime.availableProcessors(), (os?.totalMemorySize ?: runtime.maxMemory()) / MIB,
                (os?.freeMemorySize ?: runtime.freeMemory()) / MIB, Files.getFileStore(root).usableSpace / MIB,
                gpu.sorted(), probe, System.getProperty("os.name"), System.getProperty("os.arch"))
        }
    }
}

/** Operator-owned. Native CPU, memory, process and volume limits are cooperative on this runner. */
@Serializable
data class Limits(
    val cpus: Int,
    val memoryMiB: Int,
    val diskMiB: Int,
    val processes: Int,
    val taskSeconds: Int = 300,
    val processSeconds: Int = 90,
    val outputBytes: Int = 2 * 1024 * 1024,
    val strictOsLimits: Boolean = false
) {
    init {
        ensure(cpus > 0 && memoryMiB > 0 && diskMiB > 0 && processes > 0 && taskSeconds in 1..604800 &&
            processSeconds in 1..taskSeconds && outputBytes in 1024..67108864) { "Invalid execution limits" }
        ensure(!strictOsLimits, Code.UNSUPPORTED) { "This runner does not enforce OS CPU, RAM, disk or process quotas" }
    }
    companion object {
        fun adaptive(hw: Hardware): Limits {
            val cpu = maxOf(1, hw.processors / 2)
            val memory = min(hw.memoryMiB / 3, maxOf(hw.freeMemoryMiB / 2, hw.memoryMiB / 8))
            return Limits(cpu, memory.coerceIn(1, Int.MAX_VALUE.toLong()).toInt(),
                (hw.diskMiB / 10).coerceIn(1, Int.MAX_VALUE.toLong()).toInt(), (cpu.toLong() * 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }
}

class Cancellation(seconds: Int, private val cancelled: () -> Boolean = { false }) {
    private val start = System.nanoTime()
    private val duration = TimeUnit.SECONDS.toNanos(seconds.toLong())
    private val flag = AtomicBoolean(false)
    fun cancel() { flag.set(true) }
    fun elapsedMillis() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    fun check() {
        if (flag.get() || Thread.currentThread().isInterrupted || cancelled()) fail(Code.CANCELLED, "Cancelled")
        if (System.nanoTime() - start >= duration) fail(Code.TIMEOUT, "Task wall-clock budget exhausted")
    }
}

@Serializable
data class Usage(val cpus: Long, val memoryMiB: Long, val diskMiB: Long, val processes: Long)

class Governor(val root: Path, val limits: Limits = Limits.adaptive(Hardware.discover(root))) {
    private val lock = ReentrantLock(true)
    private val released = lock.newCondition()
    private var used = Usage(0, 0, 0, 0)
    val reserved: Usage get() = lock.withLock { used }
    private val hardware = Hardware.discover(root)
    val parallelism = minOf(limits.cpus, limits.processes, hardware.processors,
        (limits.memoryMiB / 128).coerceAtLeast(1)).coerceAtLeast(1)

    fun <T> reserve(request: Resources, token: Cancellation, block: () -> T): T {
        fun within(u: Usage) = u.cpus <= min(limits.cpus, hardware.processors) &&
            u.memoryMiB <= min(limits.memoryMiB.toLong(), hardware.memoryMiB) &&
            u.diskMiB <= limits.diskMiB && u.processes <= limits.processes
        fun adjust(u: Usage, sign: Long) = Usage(u.cpus + sign * request.cpus, u.memoryMiB + sign * request.memoryMiB,
            u.diskMiB + sign * request.diskMiB, u.processes + sign * request.processes)
        ensure(within(adjust(Usage(0, 0, 0, 0), 1)), Code.RESOURCE_LIMIT) { "Reservation exceeds this runner's limits" }
        lock.withLock {
            while (true) {
                token.check()
                val next = adjust(used, 1)
                val available = Files.getFileStore(root).usableSpace / MIB
                ensure(available > request.diskMiB, Code.RESOURCE_LIMIT) { "Insufficient disk space" }
                val os = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
                val lowMemory = os != null && used.processes > 0 && os.freeMemorySize / MIB < request.memoryMiB / 2
                if (within(next) && next.diskMiB < available && !lowMemory) {
                    used = next
                    break
                }
                released.await(150, TimeUnit.MILLISECONDS)
            }
        }
        try { return block() }
        finally { lock.withLock { used = adjust(used, -1); released.signalAll() } }
    }
}
