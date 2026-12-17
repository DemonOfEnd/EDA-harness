package eh.execution

import eh.kernel.Resources
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

/** Per-attempt counters. Reservations and sampled process observations have deliberately distinct names. */
internal class ResourceMeter {
    private var grants = 0L
    private var waitingNs = 0L
    private var coreNs = 0L
    private var memoryNs = 0.0
    private var maxRam = 0
    private var maxDisk = 0
    private var commands = 0L
    private var output = 0L
    private var workerElapsed = 0L
    private var observedProcesses = 0
    private var observedDisk = 0L
    private var sampledCpu = 0L
    private var cpuSamples = 0L

    @Synchronized fun reservation(request: Resources, wait: Long, held: Long) {
        grants++
        waitingNs += wait
        coreNs += request.cpus * held
        memoryNs += request.memoryMiB * held.toDouble()
        maxRam = maxOf(maxRam,request.memoryMiB)
        maxDisk = maxOf(maxDisk,request.diskMiB)
    }

    @Synchronized fun process(elapsedMs: Long, bytes: Int, processes: Int, disk: Long, cpuMs: Long?) {
        commands++
        output += bytes
        workerElapsed += elapsedMs
        observedProcesses = maxOf(observedProcesses,processes)
        observedDisk = maxOf(observedDisk,disk)
        if (cpuMs != null) {
            sampledCpu += cpuMs
            cpuSamples++
        }
    }

    @Synchronized fun snapshot() = buildJsonObject {
        put("reservations",grants)
        put("waitMs",TimeUnit.NANOSECONDS.toMillis(waitingNs))
        put("reservedCoreMs",TimeUnit.NANOSECONDS.toMillis(coreNs))
        put("reservedMiBMs",(memoryNs/1e6).toLong())
        put("largestMemoryReservationMiB",maxRam)
        put("largestDiskReservationMiB",maxDisk)
        put("workerCommands",commands)
        put("capturedOutputBytes",output)
        put("workerWallMs",workerElapsed)
        put("observedPeakProcessTree",observedProcesses)
        put("observedPeakWorkerBytes",observedDisk)
        if (cpuSamples != 0L) {
            put("sampledCpuMs",sampledCpu)
            put("commandsWithCpuSamples",cpuSamples)
        }
    }
}
