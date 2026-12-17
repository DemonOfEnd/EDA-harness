package eh.harness

import eh.kernel.*
import eh.storage.*
import eh.thermal.ThermalPolicies
import eh.vlsi.VlsiPolicies
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal fun installedPolicies() = Policies(mapOf("vlsi" to VlsiPolicies, "thermal" to ThermalPolicies,
    "bench-physical" to BenchmarkPolicies, "bench-rtl" to BenchmarkPolicies))

/** Operator-only entry point. Never registered as an MCP tool or exposed through a task. */
internal fun maintain(args: List<String>): JsonObject {
    ensure(args.size >= 3 && args[1] == "--workspace") { "Expected action --workspace DIR" }
    val action = args.first()
    val root = Path.of(args[2]).toAbsolutePath().normalize()
    val extra = args.drop(3)
    ensure(when (action) {
        "integrity" -> extra.isEmpty()
        "rebuild" -> extra.size == 2 && extra.first() == "--project" && key(extra.last()).isNotEmpty()
        "collect" -> extra.isEmpty() || extra == listOf("--apply")
        else -> false
    }) { "Invalid maintenance action or arguments" }
    ensure(!Files.isSymbolicLink(root) && Files.isRegularFile(root.resolve("harness.sqlite"),NOFOLLOW_LINKS) &&
        Files.isDirectory(root.resolve("objects"),NOFOLLOW_LINKS),Code.NOT_FOUND) { "Existing workspace required" }
    val quota = Files.getFileStore(root).totalSpace.coerceAtLeast(1)
    return Repository(root,quota,installedPolicies()).use { repo ->
        val stats = repo.integrity()
        buildJsonObject {
            put("action",action)
            put("verified",json(stats))
            when (action) {
                "rebuild" -> {
                    put("project",extra.last())
                    put("indexed",repo.rebuild(extra.last()))
                }
                "collect" -> {
                    val preview = extra.isEmpty()
                    val (count,bytes) = repo.collect(preview)
                    put("dryRun",preview)
                    put("unreferenced",count)
                    put("bytes",bytes)
                }
            }
            put("auditTip",repo.db.read { it.value("SELECT hash FROM audit ORDER BY seq DESC LIMIT 1") ?: "0".repeat(64) })
        }
    }
}
