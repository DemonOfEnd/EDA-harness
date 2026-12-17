package eh.storage

import eh.kernel.*
import kotlinx.serialization.Serializable
import java.sql.Connection

@Serializable
enum class MemoryKind { COMPONENT, PATTERN, FAILURE, DECISION, CONSTRAINT, OPTIMIZATION, SUBCIRCUIT, EVIDENCE }

@Serializable
enum class Trust { VERIFIED, REJECTED, OBSERVED }

@Serializable
data class MemoryRecord(
    val kind: MemoryKind, val scope: String, val technology: String, val technologyVersion: String,
    val trust: Trust, val title: String, val body: String, val provenance: String, val technologyManifest: String?
) {
    init {
        entity(scope)
        key(technology)
        validHash(provenance)
        technologyManifest?.let(::validHash)
        ensure(title.length in 1..256 && body.length in 1..8192 && technologyVersion.isNotBlank()) { "Invalid engineering record" }
    }
}

class EngineeringMemory(private val db: Database) {
    fun record(c: Connection, project: String, record: MemoryRecord) = with(record) {
        if (trust != Trust.OBSERVED) {
            val result = c.value("SELECT accepted FROM proofs WHERE project=? AND hash=?", project, provenance)
            ensure(result == if (trust == Trust.VERIFIED) "1" else "0", Code.INTEGRITY) { "Trust and proof disagree" }
        }
        ensure(c.value("SELECT 1 FROM refs WHERE project=? AND hash=? LIMIT 1", project, provenance) != null,
            Code.INTEGRITY) { "Unknown memory provenance" }
        val manifest = technologyManifest ?: fail(Code.INTEGRITY,"Missing memory technology")
        ensure(c.value("SELECT 1 FROM refs WHERE project=? AND hash=? LIMIT 1",project,manifest) != null,
            Code.INTEGRITY) { "Unreferenced technology" }
        c.change("INSERT OR IGNORE INTO memory_technology(project,provenance,manifest) VALUES(?,?,?)",
            project,provenance,manifest)
        ensure(c.value("SELECT manifest FROM memory_technology WHERE project=? AND provenance=?",project,provenance) == manifest,
            Code.INTEGRITY) { "Conflicting memory technology" }
        val added = c.change("""INSERT INTO memory(project,kind,scope,technology,tech_version,trust,title,body,provenance,updated)
            VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(project,kind,scope,provenance,title) DO NOTHING""",
            project, kind.name, scope, technology, technologyVersion, trust.name, title, body, provenance, System.currentTimeMillis())
        if (added == 1) {
            c.change("INSERT INTO memory_search(rowid,title,body) VALUES(last_insert_rowid(),?,?)", title, body)
        }
    }

    /** Literal terms only. The caller cannot inject FTS operators or SQL fragments. */
    fun search(project: String, text: String = "", technology: Technology? = null, kind: MemoryKind? = null,
               scope: String? = null, limit: Int = 20): List<MemoryRecord> = db.read { c ->
        ensure(text.length <= 256 && limit in 1..100) { "Invalid memory search" }
        val terms = Regex("[\\p{L}\\p{N}_]+").findAll(text).map { "\"${it.value}\"" }.toList()
        ensure(text.isBlank() || terms.isNotEmpty()) { "No searchable terms" }
        val args = mutableListOf<Any>(key(project))
        val where = mutableListOf("m.project=?")
        if (technology != null) {
            where += "m.technology=? AND m.tech_version=? AND t.manifest=?"
            args += technology.id
            args += technology.version
            args += technology.manifest
        }
        if (kind != null) { where += "m.kind=?"; args += kind.name }
        if (scope != null) { where += "m.scope=?"; args += entity(scope) }
        val join = if (terms.isNotEmpty()) {
            where += "memory_search MATCH ?"
            args += terms.joinToString(" AND ")
            "JOIN memory_search ON memory_search.rowid=m.id"
        } else ""
        args += limit
        c.query("""SELECT m.kind,m.scope,m.technology,m.tech_version,m.trust,m.title,m.body,m.provenance,t.manifest
            FROM memory m LEFT JOIN memory_technology t ON t.project=m.project AND t.provenance=m.provenance $join
            WHERE ${where.joinToString(" AND ")} ORDER BY ${if (terms.isEmpty()) "" else "rank,"} m.id DESC LIMIT ?""",
            *args.toTypedArray()) {
            MemoryRecord(MemoryKind.valueOf(it.getString(1)), it.getString(2), it.getString(3), it.getString(4),
                Trust.valueOf(it.getString(5)), it.getString(6), it.getString(7), it.getString(8),it.getString(9))
        }
    }
}
