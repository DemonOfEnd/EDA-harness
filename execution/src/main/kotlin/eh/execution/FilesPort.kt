package eh.execution

import eh.kernel.*
import eh.storage.Cas

/** Per-invocation file namespace for trusted adapters. Outputs never replace inputs. */
class FilesPort(private val cas: Cas, private val token: Cancellation, inputs: List<Artifact> = emptyList(),
                private val nativeOutputs: Set<String> = emptySet()) : ArtifactPort {
    private val byName = inputs.associateBy { it.name }.toMutableMap()
    init { ensure(byName.size == inputs.size) { "Duplicate input names" } }
    val written = mutableListOf<Artifact>()
    override fun checkCancelled() = token.check()
    fun file(name: String) = byName[name] ?: fail(Code.NOT_FOUND, "Missing input $name")
    override fun read(name: String, maxBytes: Int) = cas.bytes(file(name).blob, maxBytes)
    fun text(name: String) = cas.text(file(name).blob)
    override fun write(name: String, bytes: ByteArray, mediaType: String, representation: String): Artifact {
        checkCancelled()
        ensure(name !in byName) { "Output would overwrite $name" }
        val a = Artifact(name, cas.put(bytes), mediaType, representation, name in nativeOutputs)
        written += a
        byName[name] = a
        return a
    }
}
