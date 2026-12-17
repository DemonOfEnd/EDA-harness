package eh.storage

import eh.kernel.*
import kotlinx.serialization.Serializable
import java.sql.Connection

const val PATCH_MEDIA = "application/vnd.eh.graph-delta+json"
private val order = compareBy(Edge::source,Edge::relation,Edge::target)

/** Bounded, canonical changes relative to the exact graph object of the parent revision. */
@Serializable
data class GraphEdit(
    val base: Blob,
    val put: List<Vertex>,
    val remove: List<String>,
    val connect: List<Edge>,
    val disconnect: List<Edge>,
    val schema: Int = SCHEMA
) {
    init {
        val ids = put.map { it.id }
        ensure(schema == SCHEMA && put.size + remove.size + connect.size + disconnect.size in 1..8192 &&
            ids == ids.distinct().sorted() && remove == remove.distinct().sorted() && ids.intersect(remove.toSet()).isEmpty() &&
            connect == connect.distinct().sortedWith(order) && disconnect == disconnect.distinct().sortedWith(order) &&
            connect.intersect(disconnect.toSet()).isEmpty()) { "Invalid or ambiguous graph delta" }
        remove.forEach(::entity)
    }

    companion object {
        fun between(base: Blob, old: Graph, next: Graph): GraphEdit? {
            val prior = old.vertices.associateBy { it.id }
            val changed = next.vertices.filter { it != prior[it.id] }.sortedBy { it.id }
            val missing = (prior.keys - next.vertices.map { it.id }.toSet()).sorted()
            val oldEdges = old.edges.toSet()
            val newEdges = next.edges.toSet()
            val attach = (newEdges - oldEdges).sortedWith(order)
            val detach = (oldEdges - newEdges).sortedWith(order)
            if (changed.size + missing.size + attach.size + detach.size !in 1..8192) return null
            return GraphEdit(base,changed,missing,attach,detach)
        }
    }
}

fun Cas.graphEdit(edit: GraphEdit): Artifact {
    val bytes = Canonical.text(edit).toByteArray()
    ensure(bytes.size <= 8 * 1024 * 1024,Code.RESOURCE_LIMIT) { "Large edits require a snapshot" }
    return Artifact("graph.ehg",put(bytes),PATCH_MEDIA,"graph")
}

/** Called within the same SQL transaction as publication. Missing removals and orphaned edges reject the whole delta. */
internal fun GraphEdit.applyTo(c: Connection, project: String, sequence: Long): GraphDelta {
    key(project)
    ensure(sequence >= 2,Code.INTEGRITY) { "A graph edit requires an existing transactional base" }
    var closed = 0
    fun exists(id: String) = c.value("SELECT 1 FROM vertices WHERE project=? AND id=? AND stop IS NULL",project,id) != null
    for (edge in disconnect) {
        ensure(c.change("""UPDATE edges SET stop=? WHERE project=? AND src=? AND rel=? AND dst=?
            AND stop IS NULL AND start<?""",sequence,project,edge.source,edge.relation,edge.target,sequence) == 1,Code.INTEGRITY) {
            "Missing edge in graph delta"
        }
    }
    for (id in remove) {
        for (column in listOf("src","dst")) {
            ensure(c.value("SELECT 1 FROM edges WHERE project=? AND $column=? AND stop IS NULL LIMIT 1",project,id) == null,
                Code.INTEGRITY) { "Removal would leave a dangling edge" }
        }
        ensure(c.change("UPDATE vertices SET stop=? WHERE project=? AND id=? AND start<? AND stop IS NULL",
            sequence,project,id,sequence) == 1,Code.INTEGRITY) { "Missing vertex in graph delta" }
        closed++
    }
    for (v in put) {
        closed += c.change("UPDATE vertices SET stop=? WHERE project=? AND id=? AND start<? AND stop IS NULL",
            sequence,project,v.id,sequence)
        c.change("INSERT INTO vertices(project,id,start,kind,label,attributes) VALUES(?,?,?,?,?,?)",
            project,v.id,sequence,v.kind,v.label,Canonical.render(v.attributes))
    }
    ensure(c.value("SELECT 1 FROM vertices WHERE project=? AND stop IS NULL LIMIT 1",project) != null,
        Code.INTEGRITY) { "Graph cannot be empty" }
    for (edge in connect) {
        ensure(exists(edge.source) && exists(edge.target),Code.INTEGRITY) { "Unknown endpoint in graph delta" }
        ensure(c.change("INSERT OR IGNORE INTO edges(project,src,rel,dst,start) VALUES(?,?,?,?,?)",
            project,edge.source,edge.relation,edge.target,sequence) == 1,Code.INTEGRITY) { "Edge already present" }
    }
    return GraphDelta(put.size,closed,connect.size,disconnect.size)
}
