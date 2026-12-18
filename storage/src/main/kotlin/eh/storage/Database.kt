package eh.storage

import eh.kernel.*
import java.io.Closeable
import java.sql.*
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

fun PreparedStatement.bind(vararg args: Any?): PreparedStatement {
    args.forEachIndexed { index, value -> setObject(index + 1, value) }
    return this
}

fun Connection.change(sql: String, vararg args: Any?) =
    prepareStatement(sql).use { it.bind(*args).executeUpdate() }

fun <T> Connection.query(sql: String, vararg args: Any?, transform: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { stmt ->
        stmt.bind(*args).executeQuery().use { rs ->
            buildList { while (rs.next()) add(transform(rs)) }
        }
    }

fun <T> Connection.one(sql: String, vararg args: Any?, transform: (ResultSet) -> T): T? =
    prepareStatement(sql).use { stmt ->
        stmt.bind(*args).executeQuery().use { if (it.next()) transform(it) else null }
    }

fun Connection.value(sql: String, vararg args: Any?) = one(sql, *args) { it.getString(1) }

fun Connection.audit(project: String, action: String, subject: String) {
    val prev = value("SELECT hash FROM audit ORDER BY seq DESC LIMIT 1") ?: "0".repeat(64)
    val time = System.currentTimeMillis()
    val hash = auditHash(prev, time, project, action, subject)
    change("INSERT INTO audit(at,project,action,subject,previous,hash) VALUES(?,?,?,?,?,?)",
        time, project, action, subject, prev, hash)
}

internal fun auditHash(previous: String, time: Long, project: String, action: String, subject: String) =
    Canonical.hash(listOf(previous, time.toString(), project, action, subject))

// Storage migrations are independent of the immutable wire and CAS schemas.
private const val DATABASE_VERSION = 3

class Database(private val workspace: Workspace) : Closeable {
    private val lock = ReentrantLock(true)
    private val writer: Connection

    init {
        Class.forName("org.sqlite.JDBC")
        writer = open()
        try {
            ensure(writer.value("PRAGMA journal_mode=WAL") == "wal", Code.UNSUPPORTED) { "SQLite WAL unavailable" }
            writer.createStatement().use { s ->
                s.execute("PRAGMA synchronous=FULL")
                s.execute("PRAGMA wal_autocheckpoint=512")
                s.execute("PRAGMA journal_size_limit=16777216")
                s.execute("PRAGMA fullfsync=ON")
            }
            write { c ->
                val version = c.value("PRAGMA user_version")!!.toInt()
                ensure(version in 0..DATABASE_VERSION, Code.UNSUPPORTED) { "Incompatible SQLite schema" }
                if (version == 0) {
                    val sql = checkNotNull(javaClass.getResourceAsStream("/schema.sql")).bufferedReader().use { it.readText() }
                    c.createStatement().use { s ->
                        sql.split("\n-- statement\n").forEach { s.execute(it.trim()) }
                        s.execute("PRAGMA user_version=1")
                    }
                }
                if (version < 2) {
                    c.createStatement().use { s ->
                        // Excluding the initial snapshot keeps this index proportional to edits.
                        s.execute("CREATE INDEX vertices_added ON vertices(project,start,id) WHERE start>1")
                        s.execute("CREATE INDEX vertices_removed ON vertices(project,stop,id) WHERE stop IS NOT NULL")
                        s.execute("CREATE INDEX edges_added ON edges(project,start,src,dst) WHERE start>1")
                        s.execute("CREATE INDEX edges_removed ON edges(project,stop,src,dst) WHERE stop IS NOT NULL")
                        s.execute("PRAGMA user_version=2")
                    }
                }
                if (version < 3) {
                    c.createStatement().use { s ->
                        s.execute("""CREATE TABLE IF NOT EXISTS memory_technology(
                            project TEXT NOT NULL REFERENCES projects(id), provenance TEXT NOT NULL REFERENCES objects(hash),
                            manifest TEXT NOT NULL REFERENCES objects(hash), PRIMARY KEY(project,provenance)) WITHOUT ROWID""")
                        // Only legacy evidence with a uniquely named technology artifact can be scoped safely.
                        s.execute("""INSERT OR IGNORE INTO memory_technology(project,provenance,manifest)
                            SELECT p.project,p.hash,r.hash FROM proofs p JOIN refs r
                            ON p.project=r.project AND p.hash=r.owner AND r.name='input/technology.json'""")
                        s.execute("PRAGMA user_version=3")
                    }
                }
            }
        } catch (e: Throwable) {
            writer.close()
            throw e
        }
    }

    private fun open(): Connection {
        val db = workspace.stateFile("harness.sqlite")
        listOf("-wal", "-shm", "-journal").forEach { workspace.stateFile("harness.sqlite$it") }
        return DriverManager.getConnection("jdbc:sqlite:${db.toUri().toASCIIString()}").apply {
            createStatement().use { s ->
                s.execute("PRAGMA foreign_keys=ON")
                s.execute("PRAGMA busy_timeout=10000")
                s.execute("PRAGMA trusted_schema=OFF")
                s.execute("PRAGMA temp_store=FILE")
                s.execute("PRAGMA cache_size=-8192")
            }
        }
    }

    fun <T> read(block: (Connection) -> T): T = open().use { c ->
        c.createStatement().use { it.execute("PRAGMA query_only=ON") }
        c.autoCommit = false
        try { block(c) } finally { c.rollback() }
    }

    internal fun writing(connection: Connection) = lock.isHeldByCurrentThread && connection === writer

    fun <T> write(block: (Connection) -> T): T = lock.withLock {
        ensure(lock.holdCount == 1, Code.INTERNAL) { "Nested metadata transaction" }
        writer.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        try {
            val result = block(writer)
            writer.createStatement().use { it.execute("COMMIT") }
            result
        } catch (e: Throwable) {
            try { writer.createStatement().use { it.execute("ROLLBACK") } }
            catch (rollback: Throwable) { e.addSuppressed(rollback) }
            throw e
        }
    }

    fun flush() = lock.withLock {
        writer.createStatement().use { it.execute("PRAGMA wal_checkpoint(PASSIVE)") }
    }

    override fun close() = lock.withLock { writer.close() }
}
