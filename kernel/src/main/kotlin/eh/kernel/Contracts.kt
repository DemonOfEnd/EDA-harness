package eh.kernel

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

const val SCHEMA = 1

@Serializable
enum class Mode { QUICK, STANDARD, RESEARCH, SIGN_OFF }

@Serializable
enum class Outcome { PASS, FAIL, ERROR, TIMEOUT, UNSUPPORTED, NOT_RUN }

@Serializable
data class Blob(val hash: String, val bytes: Long) {
    init {
        validHash(hash)
        ensure(bytes >= 0) { "Invalid artifact length" }
    }
}

@Serializable
data class Artifact(
    val name: String,
    val blob: Blob,
    val mediaType: String,
    val representation: String,
    val native: Boolean = false
) {
    init {
        key(name)
        key(representation)
        ensure(mediaType.matches(Regex("[a-z0-9.+-]+/[a-z0-9.+-]+"))) { "Invalid media type" }
    }
}

@Serializable
enum class Fidelity { LOSSLESS, PROJECTION, SYNTHESIS }

@Serializable
data class Transformation(
    val inputs: List<String>, val output: String, val operation: String,
    val version: String, val fidelity: Fidelity, val preconditions: List<String>,
    val omissions: List<String> = emptyList()
) {
    init {
        inputs.forEach(::key)
        key(output)
        key(operation)
        ensure(inputs.isNotEmpty() && output !in inputs && inputs.distinct().size == inputs.size &&
            preconditions.isNotEmpty() && preconditions.all { it.isNotBlank() } && version.isNotBlank()) {
            "Missing or circular transformation inputs"
        }
        ensure((fidelity == Fidelity.LOSSLESS) == omissions.isEmpty() && omissions.all { it.isNotBlank() }) {
            "Transformations must explicitly identify information loss"
        }
    }
}

@Serializable
data class Technology(val id: String, val version: String, val manifest: String) {
    init {
        key(id)
        validHash(manifest)
        ensure(version.isNotBlank() && version.length <= 128) { "Invalid technology version" }
    }
}

@Serializable
data class Quantity(val value: Double, val unit: String) {
    init {
        ensure(value.isFinite() && unit.matches(Regex("[A-Za-z0-9%./^_-]{1,32}"))) { "Quantity needs a finite value and unit" }
    }
}

/** Immutable input. Its hash is independent of test execution order, logs and timestamps. */
@Serializable
data class Revision(
    val project: String,
    val parent: String?,
    val domain: String,
    val technology: Technology,
    val artifacts: List<Artifact>,
    val transforms: List<Transformation>,
    val restoredFrom: String? = null,
    val schema: Int = SCHEMA
) {
    init {
        key(project)
        key(domain)
        parent?.let(::validHash)
        restoredFrom?.let(::validHash)
        ensure(schema == SCHEMA, Code.UNSUPPORTED) { "Unknown revision schema" }
        val names = artifacts.map { it.name }
        ensure(names == names.distinct().sorted() && artifacts.any { it.native }) { "Artifacts need sorted unique names and a source of truth" }
        ensure(artifacts.any { it.blob.hash == technology.manifest && it.representation == "technology" }) {
            "Technology manifest missing"
        }
        val derived = transforms.map { it.output }
        ensure(derived.size == derived.distinct().size && derived.all { it in names }) { "Invalid derivation target" }
        val known = names.toMutableSet().also { it.removeAll(derived.toSet()) }
        transforms.forEach {
            ensure(known.containsAll(it.inputs)) { "Missing source or unordered derivation" }
            known += it.output
        }
        ensure(artifacts.all { it.native || it.name in derived }) { "Missing artifact provenance" }
    }
    fun hash(): String = Canonical.hash(this)
    fun artifact(name: String): Artifact = artifacts.firstOrNull { it.name == name }
        ?: fail(Code.NOT_FOUND, "Artifact $name missing")
}

@Serializable
data class Policy(
    val mode: Mode, val required: List<String>, val rules: JsonObject = JsonObject(emptyMap()),
    val schema: Int = SCHEMA
) {
    init {
        ensure(schema == SCHEMA && required.isNotEmpty() && required == required.distinct().sorted()) { "Invalid required checks" }
        required.forEach(::key)
    }
    fun hash() = Canonical.hash(this)
}

@Serializable
data class Check(
    val name: String, val status: Outcome,
    val engine: String, val version: String, val configuration: JsonObject,
    val findings: List<Diagnostic> = emptyList(),
    val artifacts: List<Artifact> = emptyList(),
    val measurements: Map<String, Quantity> = emptyMap(),
    val observation: String = ""
) {
    init {
        key(name)
        key(engine)
        ensure(version.isNotBlank()) { "Engine version or unavailable reason required" }
        ensure(artifacts.map { it.name }.toSet().size == artifacts.size) { "Duplicate check artifact" }
        if (status == Outcome.PASS) {
            ensure(observation.isNotBlank() && artifacts.any { it.blob.bytes > 0 } &&
                findings.none { it.severity >= Severity.ERROR }) { "PASS requires a positive observation and supporting artifacts" }
        } else {
            ensure(findings.isNotEmpty()) { "Missing diagnostic for non-passing check" }
        }
    }
}

@Serializable
data class Evidence(
    val revision: String, val inputs: Map<String, String>, val technology: Technology,
    val policy: Policy, val policyHash: String, val checks: List<Check>, val schema: Int = SCHEMA
) {
    init {
        validHash(revision)
        inputs.values.forEach(::validHash)
        ensure(schema == SCHEMA && policyHash == policy.hash() && inputs.isNotEmpty(), Code.INTEGRITY) { "Invalid policy or evidence schema" }
        val names = checks.map { it.name }
        ensure(names == names.distinct().sorted() && names.containsAll(policy.required), Code.INTEGRITY) {
            "Missing or duplicate verification outcome"
        }
    }
    fun validate(input: Revision, expected: Policy) {
        // A decoded JSON decimal may have a different exponent spelling than an in-memory primitive.
        // Match the exact canonical contract, including all rules. Never compare via floating-point tolerance.
        ensure(revision == input.hash() && technology == input.technology && policyHash == expected.hash() &&
            Canonical.text(policy) == Canonical.text(expected) &&
            inputs == input.artifacts.associate { it.name to it.blob.hash }, Code.INTEGRITY) { "Evidence does not match the candidate or policy" }
    }
    fun accepted() = checks.filter { it.name in policy.required }.all { it.status == Outcome.PASS }
    fun hash() = Canonical.hash(this)
}

@Serializable
data class Manifest(val revision: Blob, val evidence: Blob, val schema: Int = SCHEMA) {
    init { ensure(schema == SCHEMA) { "Unknown manifest schema" } }
}

@Serializable
data class Checkpoint(val project: String, val name: String, val revision: String) {
    init { key(project); key(name); validHash(revision) }
}

@Serializable
data class Vertex(val id: String, val kind: String, val label: String, val attributes: JsonObject = JsonObject(emptyMap())) {
    init {
        entity(id)
        key(kind)
        ensure(label.length in 1..512 && Canonical.render(attributes).length <= 16384) { "Invalid vertex data" }
    }
}

@Serializable
data class Edge(val source: String, val relation: String, val target: String) {
    init { entity(source); key(relation); entity(target) }
}

@Serializable
data class Graph(val vertices: List<Vertex>, val edges: List<Edge>) {
    init {
        val ids = vertices.map { it.id }.toSet()
        ensure(ids.size == vertices.size && edges.distinct().size == edges.size) { "Duplicate graph record" }
        ensure(edges.all { it.source in ids && it.target in ids }) { "Dangling graph edge" }
    }
}
