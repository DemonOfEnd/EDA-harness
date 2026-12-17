package eh.storage

import eh.kernel.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

@Serializable
data class Traversal(val vertices: List<Vertex>, val edges: List<Edge>, val path: List<String>, val truncated: Boolean)

@Serializable
data class GraphDelta(val verticesAdded: Int, val verticesClosed: Int, val edgesAdded: Int, val edgesClosed: Int)

enum class Direction { IN, OUT, BOTH }

/** Ordered node and edge records permit streaming a large graph into a temporary SQLite index. */
private fun encode(out: java.io.OutputStream, vertices: Sequence<Vertex>, edges: Sequence<Edge>) {
    out.bufferedWriter().use { writer ->
        vertices.forEach { writer.write("V" + Canonical.text(it) + "\n") }
        edges.forEach { writer.write("E" + Canonical.text(it) + "\n") }
    }
}

fun Cas.graph(vertices: Sequence<Vertex>, edges: Sequence<Edge>): Artifact = Artifact(
    "graph.ehg",stream { encode(it,vertices,edges) },"application/vnd.eh.graph","graph")

private fun Graph.verticesInOrder() = vertices.sortedBy { it.id }.asSequence()
private fun Graph.edgesInOrder() = edges.sortedWith(compareBy(Edge::source,Edge::relation,Edge::target)).asSequence()

fun Cas.graph(graph: Graph): Artifact = graph(graph.verticesInOrder(),graph.edgesInOrder())

fun Graph.snapshotHash(): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    encode(java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(),digest),verticesInOrder(),edgesInOrder())
    return digest.digest().hex()
}

class GraphIndex(private val db: Database, private val cas: Cas) {
    fun applyEdit(c: Connection, project: String, seq: Long, prior: Blob, file: Artifact): GraphDelta {
        ensure(db.writing(c),Code.INTEGRITY) { "Graph edit must be part of a write transaction" }
        ensure(file.mediaType == PATCH_MEDIA, Code.INTEGRITY) { "Expected a graph delta" }
        val edit = cas.decode<GraphEdit>(file.blob)
        ensure(edit.base == prior,Code.INTEGRITY) { "Graph delta targets another parent" }
        return edit.applyTo(c,project,seq)
    }

    internal fun index(c: Connection, project: String, seq: Long, prior: Blob?, rev: Revision): Blob {
        val file = rev.artifact("graph.ehg")
        if (file.blob == prior && file.mediaType != PATCH_MEDIA) return file.blob
        if (file.mediaType == PATCH_MEDIA) {
            if (rev.restoredFrom == null) {
                applyEdit(c,project,seq,prior ?: fail(Code.INTEGRITY,"Missing graph base"),file)
            } else {
                val target = c.value("SELECT seq FROM revisions WHERE project=? AND hash=?",project,rev.restoredFrom)?.toLong()
                    ?: fail(Code.INTEGRITY,"No historical graph to restore")
                ensure(target < seq,Code.INTEGRITY) { "Graph restore must reference an ancestor" }
                cas.verify(file.blob)
                prepare(c)
                c.change("""INSERT INTO next_v SELECT id,kind,label,attributes FROM vertices
                    WHERE project=? AND start<=? AND (stop IS NULL OR stop>?)""",project,target,target)
                c.change("""INSERT INTO next_e SELECT src,rel,dst FROM edges
                    WHERE project=? AND start<=? AND (stop IS NULL OR stop>?)""",project,target,target)
                merge(c,project,seq)
            }
        } else apply(c,project,seq,file.blob)
        return file.blob
    }

    /** Replace a snapshot using temporal rows. Unchanged objects retain their original start revision. */
    fun apply(c: Connection, project: String, seq: Long, snapshot: Blob): GraphDelta {
        key(project)
        ensure(seq > 0) { "Invalid snapshot number" }
        prepare(c)
        stage(c,snapshot)
        return merge(c,project,seq)
    }

    private fun prepare(c: Connection) {
        c.createStatement().use { s ->
            s.execute("CREATE TEMP TABLE IF NOT EXISTS next_v(id TEXT PRIMARY KEY,kind TEXT,label TEXT,attributes TEXT) WITHOUT ROWID")
            s.execute("CREATE TEMP TABLE IF NOT EXISTS next_e(src TEXT,rel TEXT,dst TEXT,PRIMARY KEY(src,rel,dst)) WITHOUT ROWID")
            s.execute("DELETE FROM next_e")
            s.execute("DELETE FROM next_v")
        }
    }

    private fun stage(c: Connection, snapshot: Blob) {
        try {
            c.prepareStatement("INSERT INTO next_v VALUES(?,?,?,?)").use { v ->
                c.prepareStatement("INSERT INTO next_e VALUES(?,?,?)").use { e ->
                    cas.read(snapshot) { stream ->
                        var records = 0
                        stream.bufferedReader().forEachLine { row ->
                            ensure(row.length in 2..65536, Code.INTEGRITY) { "Invalid graph record" }
                            when (row[0]) {
                                'V' -> Canonical.parse<Vertex>(row.substring(1)).let {
                                    v.bind(it.id, it.kind, it.label, Canonical.render(it.attributes)).addBatch()
                                }
                                'E' -> Canonical.parse<Edge>(row.substring(1)).let {
                                    e.bind(it.source, it.relation, it.target).addBatch()
                                }
                                else -> fail(Code.INTEGRITY, "Unknown graph record")
                            }
                            if (++records % 512 == 0) { v.executeBatch(); e.executeBatch() }
                        }
                        v.executeBatch()
                        e.executeBatch()
                    }
                }
            }
        } catch (_: java.sql.SQLException) {
            fail(Code.INTEGRITY, "Graph staging failed, check identifiers and uniqueness")
        }
    }

    private fun merge(c: Connection, project: String, seq: Long): GraphDelta {
        ensure(c.value("SELECT id FROM next_v LIMIT 1") != null &&
            c.value("SELECT 1 FROM next_e WHERE src NOT IN (SELECT id FROM next_v) OR dst NOT IN (SELECT id FROM next_v) LIMIT 1") == null,
            Code.INTEGRITY) { "Empty graph or missing endpoint" }
        val closeV = c.change("""UPDATE vertices AS v SET stop=? WHERE project=? AND stop IS NULL
            AND NOT EXISTS (SELECT 1 FROM next_v n WHERE n.id=v.id AND n.kind=v.kind AND n.label=v.label AND n.attributes=v.attributes)""", seq, project)
        val addV = c.change("""INSERT INTO vertices(project,id,start,kind,label,attributes)
            SELECT ?,n.id,?,n.kind,n.label,n.attributes FROM next_v n
            WHERE NOT EXISTS (SELECT 1 FROM vertices v WHERE v.project=? AND v.id=n.id AND v.stop IS NULL)""", project, seq, project)
        val closeE = c.change("""UPDATE edges AS e SET stop=? WHERE project=? AND stop IS NULL
            AND NOT EXISTS (SELECT 1 FROM next_e n WHERE n.src=e.src AND n.rel=e.rel AND n.dst=e.dst)""", seq, project)
        val addE = c.change("""INSERT INTO edges(project,src,rel,dst,start)
            SELECT ?,n.src,n.rel,n.dst,? FROM next_e n
            WHERE NOT EXISTS (SELECT 1 FROM edges e WHERE e.project=? AND e.src=n.src AND e.rel=n.rel AND e.dst=n.dst AND e.stop IS NULL)""", project, seq, project)
        c.change("DELETE FROM next_e")
        c.change("DELETE FROM next_v")
        return GraphDelta(addV, closeV, addE, closeE)
    }

    private fun vertex(r: ResultSet) = Vertex(r.getString(1), r.getString(2), r.getString(3), Canonical.parse<JsonObject>(r.getString(4)))

    fun list(project: String, seq: Long, kind: String? = null, after: String = "", limit: Int = 50): List<Vertex> = db.read { c ->
        ensure(limit in 1..1000) { "Invalid graph page" }
        val filter = if (kind == null) "" else " AND kind=?"
        val args = mutableListOf<Any>(key(project), after, seq, seq)
        if (kind != null) args.add(key(kind))
        args.add(limit)
        c.query("""SELECT id,kind,label,attributes FROM vertices WHERE project=? AND id>? AND start<=?
            AND (stop IS NULL OR stop>?)$filter ORDER BY id LIMIT ?""", *args.toTypedArray(), transform = ::vertex)
    }

    fun counts(project: String, seq: Long) = db.read { c ->
        c.query("""SELECT kind,count(*) FROM vertices WHERE project=? AND start<=? AND
            (stop IS NULL OR stop>?) GROUP BY kind ORDER BY kind""", project, seq, seq) { it.getString(1) to it.getLong(2) }.toMap()
    }

    fun changes(project: String, from: Long, to: Long, limit: Int): List<String> = db.read { c ->
        key(project)
        ensure(from in 0..to && limit in 1..1001) { "Invalid graph interval" }
        if (from == 0L) return@read c.query(
            "SELECT DISTINCT id FROM vertices WHERE project=? AND start<=? ORDER BY id LIMIT ?",project,to,limit
        ) { it.getString(1) }
        val select = listOf("id FROM vertices","src FROM edges","dst FROM edges").flatMap { field ->
            listOf("SELECT $field WHERE project=? AND start>1 AND start>? AND start<=?",
                "SELECT $field WHERE project=? AND stop IS NOT NULL AND stop>? AND stop<=?")
        }
        val args = select.flatMap { listOf<Any>(project,from,to) } + limit
        c.query(select.joinToString(" UNION ") + " ORDER BY 1 LIMIT ?",*args.toTypedArray()) { it.getString(1) }
    }

    private fun neighbors(c: Connection, project: String, seq: Long, id: String, incoming: Boolean, relation: String?, limit: Int): List<Edge> {
        val col = if (incoming) "dst" else "src"
        val filter = if (relation == null) "" else " AND rel=?"
        val args = mutableListOf<Any>(project, id, seq, seq)
        if (relation != null) args += key(relation)
        args += limit
        return c.query("""SELECT src,rel,dst FROM edges WHERE project=? AND $col=? AND start<=? AND
            (stop IS NULL OR stop>?)$filter ORDER BY rel,${if (incoming) "src" else "dst"} LIMIT ?""",
            *args.toTypedArray()) { Edge(it.getString(1), it.getString(2), it.getString(3)) }
    }

    fun traverse(
        project: String, seq: Long, start: String, destination: String? = null,
        direction: Direction = Direction.OUT, relation: String? = null, maxDepth: Int = 8, limit: Int = 100
    ): Traversal = db.read { c ->
        ensure(maxDepth in 0..256 && limit in 1..4096) { "Invalid traversal limits" }
        val parents = linkedMapOf<String, String?>(entity(start) to null)
        destination?.let(::entity)
        val pending = ArrayDeque<Pair<String, Int>>()
        pending.add(start to 0)
        val edges = linkedSetOf<Edge>()
        var truncated = false
        while (pending.isNotEmpty() && destination !in parents) {
            val (id, depth) = pending.removeFirst()
            for (incoming in listOf(false, true)) {
                if (incoming && direction == Direction.OUT || !incoming && direction == Direction.IN) continue
                val next = neighbors(c, project, seq, id, incoming, relation, limit + 1)
                for (e in next) {
                    val peer = if (incoming) e.source else e.target
                    if (peer !in parents) {
                        if (depth >= maxDepth || parents.size >= limit) { truncated = true; continue }
                        parents[peer] = id
                        pending.add(peer to depth + 1)
                    }
                    if (edges.size < limit * 4) edges += e else truncated = true
                }
            }
        }
        val path = if (destination == null || destination !in parents) emptyList() else
            generateSequence(destination) { parents[it] }.toList().asReversed()
        val vertices = c.prepareStatement("""SELECT id,kind,label,attributes FROM vertices WHERE project=?
            AND id=? AND start<=? AND (stop IS NULL OR stop>?)""").use { stmt ->
            parents.keys.map { find(stmt, project, seq, it) }
        }
        Traversal(vertices, edges.toList(), path, truncated || (destination != null && pending.isNotEmpty()))
    }

    private fun find(stmt: PreparedStatement, project: String, seq: Long, id: String): Vertex =
        stmt.bind(project, id, seq, seq).executeQuery().use {
            if (it.next()) vertex(it) else fail(Code.NOT_FOUND, "Entity $id absent from revision")
        }

    /** Directed DFS returns a closed witness. A truncated search cannot prove acyclicity. */
    fun cycle(project: String, seq: Long, root: String, relation: String? = null, budget: Int = 4096): Pair<List<String>, Boolean> =
        db.read { c ->
            ensure(budget in 1..100000) { "Invalid graph budget" }
            ensure(c.value("SELECT 1 FROM vertices WHERE project=? AND id=? AND start<=? AND (stop IS NULL OR stop>?)",
                project, entity(root), seq, seq) != null, Code.NOT_FOUND) { "Unknown cycle root" }
            val stack = ArrayDeque<Pair<String, Iterator<Edge>>>()
            val active = mutableSetOf<String>()
            val done = mutableSetOf<String>()
            var left = budget
            fun enter(id: String) {
                val edges = neighbors(c, project, seq, id, false, relation, left + 1)
                left -= edges.size
                stack.addLast(id to edges.iterator())
                active += id
            }
            enter(root)
            while (stack.isNotEmpty()) {
                if (left < 0) return@read emptyList<String>() to true
                val (id, iter) = stack.last()
                if (!iter.hasNext()) {
                    stack.removeLast()
                    active -= id
                    done += id
                } else {
                    val n = iter.next().target
                    if (n in active) return@read (stack.dropWhile { it.first != n }.map { it.first } + n) to false
                    if (n !in done) enter(n)
                }
            }
            emptyList<String>() to false
        }
}
