package eh.vlsi

import eh.electric.Worker
import eh.electric.GdsGuard
import eh.electric.JelibGuard
import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import java.nio.file.*

internal const val ELECTRIC_SHA = "a4fabcedfb50cf8fb04d9e0f91be80c55c026f2f5c5b1214e493128f2b8e022c"

/** Byte-only bridge. Each create, native read or verification uses a separate worker process. */
class Electric(
    private val jar: Path,
    private val workspace: Workspace,
    private val runner: ProcessRunner,
    private val token: Cancellation
) : Backend {
    private val version = "9.08"
    private val workerPath = Path.of(Worker::class.java.protectionDomain.codeSource.location.toURI())
    private val resources = Resources(1, 512, 64, 1)
    private fun pinned() = Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS) &&
        Files.newInputStream(jar, LinkOption.NOFOLLOW_LINKS).use { sha256(it) } == ELECTRIC_SHA

    override fun capabilities(): Capabilities {
        val valid = pinned()
        return Capabilities("electric", version, valid, setOf("vlsi"), setOf("circuit", "schematic", "layout"),
            setOf("create", "read", "layout", "layout-check"), setOf("jelib","gdsii-rectangles"), setOf("jelib", "spice", "gdsii"),
            setOf("schematic-drc","layout-drc","ncc","gds-roundtrip"),
            resources, setOf("JVM17"), Isolation.DEDICATED_JVM, if (valid) null else "Missing or unpinned Electric JAR")
    }

    override fun execute(operation: String, arguments: JsonObject, artifacts: ArtifactPort): JsonObject {
        ensure(operation in setOf("create", "read", "layout", "layout-check") && arguments.isEmpty()) { "Invalid Electric operation" }
        ensure(pinned(), Code.UNSUPPORTED) { "Electric JAR missing or hash mismatch" }
        return workspace.transient { dir ->
            artifacts.checkCancelled()
            val inputs = when (operation) {
                "create" -> listOf("circuit.tsv")
                "read" -> listOf("design.jelib")
                "layout" -> listOf("extracted.tsv")
                else -> listOf("design.jelib","layout.jelib","layout.gds")
            }
            for (name in inputs) {
                val input = artifacts.read(name, 4 * 1024 * 1024)
                val path = Files.write(dir.resolve(name), input, StandardOpenOption.CREATE_NEW)
                try {
                    when (name) {
                        "design.jelib" -> JelibGuard.validate(path)
                        "layout.jelib" -> JelibGuard.layout(path)
                        "layout.gds" -> GdsGuard.parse(input)
                    }
                } catch (e: java.io.IOException) { fail(Code.INVALID_INPUT, "Unsupported $name. ${e.message?.take(160)}") }
            }
            val cp = listOf(workerPath, jar.toAbsolutePath()).joinToString(java.io.File.pathSeparator)
            val result = runner.run(runner.tools.java, listOf(
                "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Duser.home=$dir", "-Djava.io.tmpdir=$dir",
                "-XX:ActiveProcessorCount=1", "-Xmx384m", "-cp", cp, "eh.electric.Worker", operation
            ), dir, resources, token)
            val log = artifacts.write("electric-$operation.log", result.log.toByteArray(), "text/plain", "evidence")
            val marker = dir.resolve("completed.tsv")
            ensure(result.exit == 0 && Files.isRegularFile(marker) && Files.readString(marker) == "$operation\t$version\n",
                Code.ENGINE_ERROR) { "Electric $operation did not complete successfully. Log ${log.blob.hash}" }
            fun output(filename: String, type: String, ir: String) {
                val file = dir.resolve(filename)
                ensure(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) in 1..(8L * MIB),
                    Code.ENGINE_ERROR) { "Invalid Electric output $filename" }
                artifacts.write(filename, Files.readAllBytes(file), type, ir)
            }
            if (operation == "create") output("design.jelib", "application/vnd.electric.jelib", "schematic")
            else if (operation == "layout") {
                output("layout.jelib", "application/vnd.electric.jelib", "layout")
                output("layout.gds", "application/vnd.gdsii", "layout")
            } else if (operation == "layout-check") {
                val logLines = result.log.lines()
                ensure(logLines.count { it == "Library Read found 0 errors, 0 warnings!" } == 2 &&
                    logLines.count { it == "GDS Output found 0 errors, 0 warnings!" } == 2 &&
                    logLines.any { "Checking cell " in it } && logLines.none { "WARNING: GDS Export" in it },
                    Code.ENGINE_ERROR) { "Incomplete layout verification" }
                for (report in listOf("layout-drc.tsv","ncc.tsv","gds.tsv")) output(report,"text/tab-separated-values","evidence")
                for (file in listOf("native.gds","roundtrip.gds")) output(file,"application/vnd.gdsii","layout")
            } else {
                ensure("Library Read found 0 errors, 0 warnings!" in result.log, Code.ENGINE_ERROR) { "Electric reported import problems" }
                output("extracted.tsv", "text/tab-separated-values", "circuit")
                output("stats.tsv", "text/tab-separated-values", "evidence")
                output("drc.tsv", "text/tab-separated-values", "evidence")
                output("design.spi", "text/plain", "spice")
            }
            buildJsonObject {
                put("version", version)
                put("jar", ELECTRIC_SHA)
                put("operation", operation)
                put("elapsedMs", result.elapsedMs)
                put("peakProcesses", result.peakProcesses)
            }
        }
    }
}

class FilesPort(private val cas: Cas, private val token: Cancellation, inputs: List<Artifact> = emptyList()) : ArtifactPort {
    private val byName = inputs.associateBy { it.name }.toMutableMap()
    val written = mutableListOf<Artifact>()
    override fun checkCancelled() = token.check()
    fun file(name: String) = byName[name] ?: fail(Code.NOT_FOUND, "Missing input $name")
    override fun read(name: String, maxBytes: Int) = cas.bytes(file(name).blob, maxBytes)
    fun text(name: String) = cas.text(file(name).blob)
    override fun write(name: String, bytes: ByteArray, mediaType: String, representation: String): Artifact {
        checkCancelled()
        ensure(name !in byName) { "Output would overwrite $name" }
        val a = Artifact(name, cas.put(bytes), mediaType, representation, name == "design.jelib")
        written += a
        byName[name] = a
        return a
    }
}
