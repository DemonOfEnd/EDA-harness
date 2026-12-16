package eh.kernel

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.ServiceLoader

@Serializable
data class Resources(val cpus: Int = 1, val memoryMiB: Int, val diskMiB: Int, val processes: Int = 1) {
    init { ensure(listOf(cpus, memoryMiB, diskMiB, processes).all { it > 0 }) { "Invalid resource reservation" } }
}

@Serializable
enum class Isolation { IN_PROCESS, SUBPROCESS, DEDICATED_JVM, REMOTE }

@Serializable
data class Capabilities(
    val id: String, val version: String, val available: Boolean,
    val domains: Set<String>, val representations: Set<String>, val operations: Set<String>,
    val imports: Set<String>, val exports: Set<String>, val verification: Set<String>,
    val resources: Resources, val platforms: Set<String>, val isolation: Isolation,
    val diagnostic: String? = null, val api: Int = SCHEMA
) {
    init {
        key(id)
        listOf(domains, representations, operations, platforms).forEach {
            ensure(it.isNotEmpty() && it.none(String::isBlank)) { "Empty backend capability" }
        }
        ensure(version.isNotBlank() && (available || !diagnostic.isNullOrBlank())) { "Missing backend state" }
    }
}

/** A backend gets a scoped port for bytes. There are no filesystem paths in a request. */
interface ArtifactPort {
    fun read(name: String, maxBytes: Int): ByteArray
    fun write(name: String, bytes: ByteArray, mediaType: String, representation: String): Artifact
    fun checkCancelled()
}

interface Backend {
    fun capabilities(): Capabilities
    fun execute(operation: String, arguments: JsonObject, artifacts: ArtifactPort): JsonObject
}

/** Plugin classes are supplied by the operator's classpath, never by a design. */
class Registry(backends: Iterable<Backend>) {
    private val byId = linkedMapOf<String, Pair<Capabilities, Backend>>()

    init {
        for (backend in backends) {
            val cap = backend.capabilities()
            ensure(cap.api == SCHEMA, Code.UNSUPPORTED) { "Incompatible backend ${cap.id}" }
            ensure(byId.putIfAbsent(cap.id, cap to backend) == null, Code.CONFLICT) { "Duplicate backend ${cap.id}" }
        }
    }
    fun list() = byId.values.map { it.first }.sortedBy { it.id }
    fun invoke(id: String, op: String, arguments: JsonObject, artifacts: ArtifactPort): JsonObject {
        val (cap, backend) = byId[id] ?: fail(Code.UNSUPPORTED, "Unknown backend")
        ensure(cap.available && op in cap.operations, Code.UNSUPPORTED) { "$id cannot perform $op" }
        artifacts.checkCancelled()
        return backend.execute(op, arguments, artifacts)
    }
    companion object {
        fun discover(builtIn: List<Backend>): Registry = Registry(builtIn + ServiceLoader.load(Backend::class.java).toList())
    }
}
