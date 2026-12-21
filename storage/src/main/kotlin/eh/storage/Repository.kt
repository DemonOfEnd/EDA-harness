package eh.storage

import eh.kernel.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.Closeable
import java.nio.file.Path
import java.sql.Connection
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

fun interface PolicySource {
    fun forDomain(domain: String, mode: Mode): Policy
    fun forRevision(revision: Revision, mode: Mode): Policy = forDomain(revision.domain, mode)
}

fun interface Verifier {
    fun verify(candidate: Revision, policy: Policy): Evidence
}

enum class Phase { RESERVED, STAGED, BEFORE_COMMIT, AFTER_COMMIT }

@Serializable
data class Publication(val revision: String, val proof: String, val manifest: String, val sequence: Long)

@Serializable
data class ProofEntry(
    val proof: String, val createdAtMs: Long, val mode: Mode, val policyHash: String,
    val accepted: Boolean, val statuses: Map<String, Outcome>, val findings: Int
)

@Serializable
data class ProofPage(
    val revision: String, val publicationProof: String?, val entries: List<ProofEntry>, val nextBefore: String?
)

@Serializable
data class Integrity(val revisions: Long, val objects: Long, val bytes: Long, val events: Long, val proofs: Long)

@Serializable
data class Head(val project: String, val revision: String?, val sequence: Long)

private data class Sealed(val revision: Blob, val proof: Blob, val manifest: Blob, val refs: Map<String, Blob>)

class Repository(
    directory: Path, quota: Long,
    private val policies: PolicySource,
    private val faultPoint: (Phase) -> Unit = {}
) : Closeable {
    val workspace = Workspace(directory)
    val db: Database
    val cas: Cas
    val graph: GraphIndex
    val memory: EngineeringMemory
    private val maintenance = ReentrantReadWriteLock(true)

    init {
        try {
            workspace.cleanInterrupted()
            db = Database(workspace)
            try {
                cas = Cas(workspace, quota)
                graph = GraphIndex(db, cas)
                memory = EngineeringMemory(db)
                db.write { c ->
                    val n = c.change("UPDATE requests SET state='ABORTED' WHERE state='BUILDING'")
                    if (n > 0) c.audit("system", "recovered", n.toString())
                }
            } catch (e: Throwable) {
                db.close()
                throw e
            }
        } catch (e: Throwable) {
            workspace.close()
            throw e
        }
    }

    fun <T> active(block: () -> T) = maintenance.read(block)

    fun open(project: String): Head = db.write { c ->
        if (c.change("INSERT OR IGNORE INTO projects(id) VALUES(?)", key(project)) == 1) c.audit(project, "open", project)
        head(c, project)
    }

    private fun head(c: Connection, project: String): Head = c.one(
        "SELECT head,seq FROM projects WHERE id=?", key(project)
    ) { Head(project, it.getString(1), it.getLong(2)) } ?: fail(Code.NOT_FOUND, "Open project first")

    fun head(project: String): Head = db.read { head(it, project) }

    private fun publication(c: Connection, project: String, hash: String): Publication =
        c.one("SELECT proof,manifest,seq FROM revisions WHERE project=? AND hash=?", key(project), validHash(hash)) {
            Publication(hash, it.getString(1), it.getString(2), it.getLong(3))
        } ?: fail(Code.NOT_FOUND, "Unknown published revision")

    fun publication(project: String, hash: String? = null) = db.read { c ->
        publication(c, project, hash ?: head(c, project).revision ?: fail(Code.NOT_FOUND, "No published revision"))
    }

    fun history(project: String, limit: Int = 20, before: Long = Long.MAX_VALUE) = db.read { c ->
        ensure(limit in 1..100 && before > 0) { "Invalid history page" }
        c.query("SELECT hash,proof,manifest,seq FROM revisions WHERE project=? AND seq<? ORDER BY seq DESC LIMIT ?",
            key(project), before, limit) { Publication(it.getString(1), it.getString(2), it.getString(3), it.getLong(4)) }
    }

    private fun objectRef(c: Connection, project: String, hash: String): Blob =
        c.one("""SELECT o.bytes FROM refs r JOIN objects o ON o.hash=r.hash
            WHERE r.project=? AND r.hash=? LIMIT 1""", key(project), validHash(hash)) { Blob(hash, it.getLong(1)) }
            ?: fail(Code.NOT_FOUND, "Artifact is not referenced by this project")

    fun reference(project: String, hash: String) = db.read { objectRef(it, project, hash) }

    private fun load(c: Connection, project: String, hash: String): Revision {
        val rev = cas.decode<Revision>(objectRef(c, project, hash))
        ensure(rev.project == project && rev.hash() == hash, Code.INTEGRITY) { "Invalid revision body" }
        return rev
    }

    fun revision(project: String, hash: String? = null): Revision = db.read { c ->
        val id = hash ?: head(c, project).revision ?: fail(Code.NOT_FOUND, "No published revision")
        publication(c, project, id)
        load(c, project, id)
    }

    fun evidence(project: String, proof: String): Evidence = verifiedInput(project,proof).second

    /** Detached candidates are accessible only through a project-owned proof. */
    fun verifiedInput(project: String, proof: String): Pair<Revision,Evidence> =
        db.read { c -> proofRecord(c,project,proof) }

    private fun proofRecord(c: Connection, project: String, proof: String): Pair<Revision,Evidence> {
        val row = c.one("SELECT revision,policy,mode,accepted FROM proofs WHERE project=? AND hash=?",
            key(project),validHash(proof)) {
            listOf(it.getString(1),it.getString(2),it.getString(3),it.getString(4))
        } ?: fail(Code.NOT_FOUND, "Unknown proof")
        val rev = load(c,project,row[0])
        val proofRef = objectRef(c,project,proof)
        val ev = cas.decode<Evidence>(proofRef)
        ev.validate(rev,policies.forRevision(rev,ev.policy.mode))
        ensure(ev.hash() == proof && ev.policyHash == row[1] && ev.policy.mode.name == row[2] &&
            row[3] == (if (ev.accepted()) "1" else "0"),Code.INTEGRITY) { "Proof index mismatch" }
        val input = objectRef(c,project,row[0])
        val manifest = Manifest(input,proofRef)
        val record = objectRef(c,project,Canonical.hash(manifest))
        ensure(cas.decode<Manifest>(record) == manifest,Code.INTEGRITY) { "Proof manifest mismatch" }
        val refs = c.query("""SELECT r.name,r.hash,o.bytes FROM refs r JOIN objects o ON r.hash=o.hash
            WHERE r.project=? AND r.owner=?""",project,proof) {
            it.getString(1) to Blob(it.getString(2),it.getLong(3))
        }.toMap()
        ensure(refs == references(rev,ev,input,proofRef,record),Code.INTEGRITY) { "Invalid proof-owned references" }
        return rev to ev
    }

    fun published(project: String, hash: String): Publication? = db.read { c ->
        if (c.value("SELECT 1 FROM revisions WHERE project=? AND hash=?",key(project),validHash(hash)) != null)
            publication(c,project,hash) else null
    }

    /** The cursor also pins the revision if HEAD moves. Hash orders runs tied on the same millisecond. */
    fun proofPage(project: String, revision: String?, before: String?, rejectedOnly: Boolean, limit: Int): ProofPage =
        db.read { c ->
            ensure(limit in 1..100) { "Invalid proof page" }
            val cursor = before?.let { proofRecord(c,project,it).second }
            val id = revision?.let(::validHash) ?: cursor?.revision ?: head(c,project).revision
                ?: fail(Code.NOT_FOUND, "No published revision")
            ensure(cursor == null || (cursor.revision == id && !(rejectedOnly && cursor.accepted())), Code.NOT_FOUND) {
                "Unknown proof cursor for this selection"
            }
            val time = if (before == null) Long.MAX_VALUE else
                c.one("SELECT created FROM proofs WHERE project=? AND hash=?",project,before) { it.getLong(1) }
                    ?: fail(Code.INTEGRITY, "Missing proof timestamp")
            val published = c.value("SELECT proof FROM revisions WHERE project=? AND hash=?",key(project),id)
            if (published != null) {
                val ev = proofRecord(c,project,published).second
                ensure(ev.revision == id && ev.accepted(),Code.INTEGRITY) { "Invalid publication proof" }
            } else {
                ensure(c.value("SELECT 1 FROM proofs WHERE project=? AND revision=? LIMIT 1",project,id) != null,
                    Code.NOT_FOUND) { "Unknown revision" }
            }
            val rows = c.query("""SELECT hash,created FROM proofs WHERE project=? AND revision=?
                AND (?=0 OR accepted=0) AND created<=? AND (created<? OR hash>?)
                ORDER BY created DESC,hash LIMIT ?""",
                project,id,if (rejectedOnly) 1 else 0,time,time,before ?: "",limit+1) {
                it.getString(1) to it.getLong(2)
            }
            val entries = rows.take(limit).map { (hash,created) ->
                val ev = proofRecord(c,project,hash).second
                ensure(ev.revision == id,Code.INTEGRITY) { "Unexpected proof revision" }
                ProofEntry(hash,created,ev.policy.mode,ev.policyHash,ev.accepted(),
                    ev.checks.associate { it.name to it.status },ev.checks.sumOf { it.findings.size })
            }
            ProofPage(id,published,entries,if (rows.size > limit) entries.last().proof else null)
        }

    fun failedProofs(project: String, revision: String, limit: Int): List<String> = db.read { c ->
        ensure(limit in 1..101) { "Invalid proof limit" }
        c.query("""SELECT hash FROM proofs WHERE project=? AND revision=? AND accepted=0
            ORDER BY created DESC,hash LIMIT ?""",key(project),validHash(revision),limit) { it.getString(1) }
    }

    private fun reserve(project: String, base: String?, token: String, request: String): Publication? = db.write { c ->
        key(token)
        validHash(request)
        base?.let(::validHash)
        val current = head(c, project)
        val seen = c.one("SELECT request,base,state,result,proof FROM requests WHERE project=? AND token=?", project, token) {
            listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5))
        }
        if (seen != null) {
            ensure(seen[0] == request && seen[1] == base, Code.CONFLICT) { "Idempotency key already bound to another request" }
            when (seen[2]) {
                "PUBLISHED" -> return@write publication(c, project, seen[3]!!)
                "REJECTED" -> rejected(seen[4]!!)
                "BUILDING" -> fail(Code.BUSY, "Request already running")
            }
        }
        ensure(current.revision == base, Code.CONFLICT) { "Base revision has changed" }
        c.change("""INSERT INTO requests(project,token,request,base,state) VALUES(?,?,?,?,'BUILDING')
            ON CONFLICT(project,token) DO UPDATE SET state='BUILDING'""", project, token, request, base)
        c.audit(project, "begin", request)
        null
    }

    private fun rejected(proof: String): Nothing = fail(Code.VERIFICATION_FAILED,
        "Mandatory verification failed. Candidate retained for inspection.", buildJsonObject { put("proof", proof) })

    private fun seal(rev: Revision, policy: Policy, ev: Evidence): Sealed {
        ev.validate(rev, policy)
        val input = cas.json(rev)
        val proof = cas.json(ev)
        val manifest = cas.json(Manifest(input, proof))
        val refs = references(rev,ev,input,proof,manifest)
        refs.values.distinct().forEach(cas::verify)
        return Sealed(input, proof, manifest, refs)
    }

    private fun references(rev: Revision, ev: Evidence, input: Blob, proof: Blob, manifest: Blob): Map<String,Blob> {
        val refs = linkedMapOf("revision" to input, "proof" to proof, "manifest" to manifest)
        rev.artifacts.forEach { refs["input/${it.name}"] = it.blob }
        ev.checks.forEach { check ->
            check.artifacts.forEach {
                ensure(refs.put("${check.name}/${it.name}",it.blob) == null,Code.INTEGRITY) {
                    "Duplicate input or check reference"
                }
            }
        }
        return refs
    }

    fun attach(c: Connection, project: String, owner: String, name: String, blob: Blob) {
        c.change("INSERT OR IGNORE INTO objects(hash,bytes) VALUES(?,?)", blob.hash, blob.bytes)
        ensure(c.value("SELECT bytes FROM objects WHERE hash=?", blob.hash) == blob.bytes.toString(), Code.INTEGRITY) {
            "Object size conflict"
        }
        c.change("INSERT OR IGNORE INTO refs(project,owner,name,hash) VALUES(?,?,?,?)", project, owner, name, blob.hash)
        ensure(c.value("SELECT hash FROM refs WHERE project=? AND owner=? AND name=?", project, owner, name) == blob.hash,
            Code.INTEGRITY) { "Object reference conflict" }
    }

    private fun record(c: Connection, rev: Revision, ev: Evidence, sealed: Sealed, published: Boolean) {
        val project = rev.project
        val proof = sealed.proof.hash
        sealed.refs.forEach { (name, blob) -> attach(c, project, proof, name, blob) }
        c.change("""INSERT OR IGNORE INTO proofs(project,hash,revision,policy,accepted,mode,created)
            VALUES(?,?,?,?,?,?,?)""", project, proof, sealed.revision.hash, ev.policyHash,
            if (ev.accepted()) 1 else 0, ev.policy.mode.name, System.currentTimeMillis())
        val kind = when {
            !ev.accepted() -> MemoryKind.FAILURE
            published && ev.policy.mode != Mode.QUICK -> MemoryKind.COMPONENT
            else -> MemoryKind.EVIDENCE
        }
        val report = ev.checks.joinToString(", ") { "${it.name}=${it.status}" } + " " +
            ev.checks.flatMap { it.findings }.joinToString(" ") { it.message }
        memory.record(c, project, MemoryRecord(kind, rev.domain, rev.technology.id, rev.technology.version,
            if (ev.accepted()) Trust.VERIFIED else Trust.REJECTED, "${ev.policy.mode} ${sealed.revision.hash.take(16)}",
            report.take(8192), proof,rev.technology.manifest))
        if (published && ev.accepted()) {
            val tech = rev.technology
            fun remember(type: MemoryKind, item: Artifact, label: String, text: String, trust: Trust) {
                memory.record(c,project,MemoryRecord(type,"${rev.domain}/${item.representation}",tech.id,tech.version,
                    trust,"$label ${item.name}",text.take(8192),proof,tech.manifest))
            }
            for (file in rev.artifacts) {
                val summary = "${file.name} sha256=${file.blob.hash} revision=${sealed.revision.hash}"
                val details = if (file.mediaType == "application/json" && file.blob.bytes <= 4096L &&
                    file.representation in setOf("intent","architecture","constraint","technology")) {
                    "$summary " + Canonical.render(cas.decode<kotlinx.serialization.json.JsonElement>(file.blob))
                } else summary
                when (file.representation) {
                    "intent" -> remember(MemoryKind.DECISION,file,"Selected",details,Trust.OBSERVED)
                    "constraint","technology" -> remember(MemoryKind.CONSTRAINT,file,"Applied",details,Trust.OBSERVED)
                    "architecture" -> if (ev.policy.mode != Mode.QUICK)
                        remember(MemoryKind.PATTERN,file,"Architecture",details,Trust.VERIFIED)
                    "schematic" -> if (ev.policy.mode != Mode.QUICK && file.native)
                        remember(MemoryKind.SUBCIRCUIT,file,"Reusable schematic",
                            "$summary policy=${ev.policyHash}. Revalidate in the receiving design.",Trust.VERIFIED)
                }
            }
        }
        c.audit(project, if (ev.accepted()) "verified" else "rejected", proof)
    }

    /** The verifier and required policy come from the trusted process, never from an imported file. */
    fun mutate(project: String, base: String?, token: String, requestHash: String, mode: Mode, verifier: Verifier,
               beforePublish: () -> Unit = {}, generate: (Revision?) -> Revision): Publication = active {
        ensure(mode != Mode.SIGN_OFF, Code.POLICY) { "SIGN_OFF accepts only published immutable inputs" }
        val replay = reserve(project, base, token, requestHash)
        if (replay != null) {
            validatePublication(project, replay)
            return@active replay
        }
        try {
            faultPoint(Phase.RESERVED)
            val previous = base?.let { revision(project, it) }
            previous?.artifacts?.forEach { cas.verify(it.blob) }
            val rev = generate(previous)
            ensure(rev.project == project && rev.parent == base && (previous == null || previous.domain == rev.domain),
                Code.INTEGRITY) { "Invalid candidate lineage" }
            if (rev.restoredFrom != null) {
                val restored = revision(project, rev.restoredFrom)
                ensure(restored.copy(parent = base, restoredFrom = rev.restoredFrom) == rev, Code.INTEGRITY) { "Modified restoration" }
            }
            val policy = policies.forRevision(rev, mode)
            ensure(policy.mode == mode, Code.POLICY) { "Policy mode mismatch" }
            val ev = verifier.verify(rev, policy)
            val sealed = seal(rev, policy, ev)
            faultPoint(Phase.STAGED)
            val pub = db.write { c ->
                val current = head(c, project)
                ensure(current.revision == base, Code.CONFLICT) { "Concurrent publication" }
                record(c, rev, ev, sealed, ev.accepted())
                if (!ev.accepted()) {
                    c.change("UPDATE requests SET state='REJECTED',proof=? WHERE project=? AND token=?", sealed.proof.hash, project, token)
                    return@write null
                }
                val seq = current.sequence + 1
                val result = Publication(sealed.revision.hash, sealed.proof.hash, sealed.manifest.hash, seq)
                graph.index(c,project,seq,previous?.artifact("graph.ehg")?.blob,rev)
                beforePublish()
                c.change("INSERT INTO revisions(project,hash,seq,parent,manifest,proof,created) VALUES(?,?,?,?,?,?,?)",
                    project, result.revision, seq, base, result.manifest, result.proof, System.currentTimeMillis())
                val updated = c.change("UPDATE projects SET head=?,seq=? WHERE id=? AND head IS ? AND seq=?",
                    result.revision, seq, project, base, current.sequence)
                ensure(updated == 1, Code.CONFLICT) { "Head changed while publishing" }
                c.change("UPDATE requests SET state='PUBLISHED',result=?,proof=? WHERE project=? AND token=?",
                    result.revision, result.proof, project, token)
                c.audit(project, "publish", result.manifest)
                faultPoint(Phase.BEFORE_COMMIT)
                result
            } ?: rejected(sealed.proof.hash)
            faultPoint(Phase.AFTER_COMMIT)
            pub
        } catch (e: Throwable) {
            try {
                db.write { c ->
                    val aborted = c.change("UPDATE requests SET state='ABORTED' WHERE project=? AND token=? AND state='BUILDING'", project, token)
                    if (aborted == 1) c.audit(project, "abort", requestHash)
                }
            } catch (rollback: Throwable) { e.addSuppressed(rollback) }
            throw e
        }
    }

    fun check(project: String, hash: String, mode: Mode, verifier: Verifier): Evidence =
        evaluate(revision(project, hash), mode, verifier)

    /** Detached candidates are retained with their own proof, never installed as HEAD. */
    fun evaluate(rev: Revision, mode: Mode, verifier: Verifier): Evidence = active {
        if (mode == Mode.SIGN_OFF) {
            ensure(revision(rev.project, rev.hash()) == rev, Code.POLICY) { "SIGN_OFF requires a published revision" }
        }
        rev.artifacts.forEach { cas.verify(it.blob) }
        val policy = policies.forRevision(rev, mode)
        ensure(policy.mode == mode, Code.POLICY) { "Policy mode mismatch" }
        val ev = verifier.verify(rev, policy)
        val sealed = seal(rev, policy, ev)
        db.write { c -> record(c, rev, ev, sealed, false) }
        ev
    }

    fun checkpoint(project: String, name: String, revision: String): Checkpoint = db.write { c ->
        val cp = Checkpoint(project, name, revision)
        publication(c, project, revision)
        if (c.change("INSERT OR IGNORE INTO checkpoints(project,name,revision) VALUES(?,?,?)", project, name, revision) == 1)
            c.audit(project, "checkpoint", "$name/$revision")
        ensure(c.value("SELECT revision FROM checkpoints WHERE project=? AND name=?", project, name) == revision,
            Code.CONFLICT) { "Checkpoint already names another revision" }
        cp
    }

    fun restore(project: String, base: String, name: String, token: String, mode: Mode, verifier: Verifier,
                beforePublish: () -> Unit = {}): Publication {
        val target = db.read { c -> c.value("SELECT revision FROM checkpoints WHERE project=? AND name=?", key(project), key(name)) }
            ?: fail(Code.NOT_FOUND, "No such checkpoint")
        return mutate(project, base, token, Canonical.hash(listOf("restore", base, name, target, mode.name)), mode,
            verifier, beforePublish) { revision(project, target).copy(parent = base, restoredFrom = target) }
    }

    fun compare(project: String, first: String, second: String): Map<String, List<String?>> {
        val a = revision(project, first).artifacts.associate { it.name to it.blob.hash }
        val b = revision(project, second).artifacts.associate { it.name to it.blob.hash }
        return (a.keys + b.keys).sorted().filter { a[it] != b[it] }.associateWith { listOf(a[it], b[it]) }
    }

    fun rebuild(project: String): Long = maintenance.write {
        db.write { c ->
            val h = head(c, project)
            c.change("DELETE FROM vertices WHERE project=?", project)
            c.change("DELETE FROM edges WHERE project=?", project)
            var last: Blob? = null
            for (seq in 1..h.sequence) {
                val hash = c.value("SELECT hash FROM revisions WHERE project=? AND seq=?", project, seq)
                    ?: fail(Code.INTEGRITY, "Revision chain gap")
                last = graph.index(c,project,seq,last,load(c,project,hash))
            }
            c.audit(project, "graph-rebuild", h.sequence.toString())
            h.sequence
        }
    }

    fun collect(dryRun: Boolean = true): Pair<Int, Long> = maintenance.write {
        db.write { c ->
            val stats = c.prepareStatement("SELECT 1 FROM objects WHERE hash=?").use { s ->
                cas.collect({ hash -> s.bind(hash).executeQuery().use { it.next() } }, dryRun)
            }
            if (!dryRun) c.audit("system", "gc", "${stats.first}/${stats.second}")
            stats
        }
    }

    private fun validatePublication(project: String, pub: Publication) = db.read { c -> validatePublication(c, project, pub) }

    private fun validatePublication(c: Connection, project: String, pub: Publication) {
        val m = cas.decode<Manifest>(objectRef(c, project, pub.manifest))
        ensure(m.revision == objectRef(c, project, pub.revision) && m.evidence == objectRef(c, project, pub.proof),
            Code.INTEGRITY) { "Manifest reference mismatch" }
        val (body,evidence) = proofRecord(c,project,pub.proof)
        ensure(evidence.revision == pub.revision && evidence.policy.mode != Mode.SIGN_OFF &&
            evidence.accepted() && Canonical.hash(m) == pub.manifest, Code.INTEGRITY) { "Published revision lacks required evidence" }
        (body.artifacts + evidence.checks.flatMap { it.artifacts }).forEach {
            ensure(objectRef(c, project, it.blob.hash) == it.blob, Code.INTEGRITY) { "Incorrect artifact size" }
            cas.verify(it.blob)
        }
    }

    fun integrity(): Integrity = maintenance.read {
        db.read { c ->
            ensure(c.value("PRAGMA quick_check") == "ok" && c.value("PRAGMA foreign_key_check") == null, Code.INTEGRITY) {
                "SQLite integrity failure"
            }
            var objects = 0L
            var bytes = 0L
            var revisions = 0L
            var events = 0L
            var proofs = 0L
            c.createStatement().use { stmt ->
                stmt.executeQuery("SELECT hash,bytes FROM objects").use { r ->
                    while (r.next()) {
                        val blob = Blob(r.getString(1), r.getLong(2))
                        cas.verify(blob)
                        bytes += blob.bytes
                        objects++
                    }
                }
                var prev = "0".repeat(64)
                stmt.executeQuery("SELECT seq,at,project,action,subject,previous,hash FROM audit ORDER BY seq").use { r ->
                    while (r.next()) {
                        val expected = auditHash(prev, r.getLong(2), r.getString(3), r.getString(4), r.getString(5))
                        ensure(r.getLong(1) == ++events && prev == r.getString(6) && expected == r.getString(7),
                            Code.INTEGRITY) { "Audit chain failure" }
                        prev = expected
                    }
                }
                stmt.executeQuery("SELECT project,hash FROM proofs").use { r ->
                    while (r.next()) {
                        proofRecord(c,r.getString(1),r.getString(2))
                        proofs++
                    }
                }
                stmt.executeQuery("SELECT id,head,seq FROM projects").use { r ->
                    while (r.next()) {
                        val project = r.getString(1)
                        var parent: String? = null
                        for (seq in 1..r.getLong(3)) {
                            val row = c.one("SELECT hash,proof,manifest,parent FROM revisions WHERE project=? AND seq=?", project, seq) {
                                Publication(it.getString(1), it.getString(2), it.getString(3), seq) to it.getString(4)
                            } ?: fail(Code.INTEGRITY, "Missing revision")
                            ensure(parent == row.second && load(c, project, row.first.revision).parent == parent,
                                Code.INTEGRITY) { "Invalid parent chain" }
                            // All object contents, proof owners and policies have already been checked in this snapshot.
                            val pub = row.first
                            val manifest = Manifest(objectRef(c,project,pub.revision),objectRef(c,project,pub.proof))
                            ensure(Canonical.hash(manifest) == pub.manifest &&
                                c.value("""SELECT 1 FROM proofs WHERE project=? AND hash=? AND revision=?
                                    AND accepted=1 AND mode<>'SIGN_OFF'""",project,pub.proof,pub.revision) != null,
                                Code.INTEGRITY) { "Invalid publication binding" }
                            parent = pub.revision
                            revisions++
                        }
                        ensure(parent == r.getString(2), Code.INTEGRITY) { "Broken head" }
                    }
                }
            }
            ensure(c.value("SELECT count(*) FROM revisions")!!.toLong() == revisions, Code.INTEGRITY) { "Unreachable revisions" }
            checkIndexes(c)
            Integrity(revisions, objects, bytes, events, proofs)
        }
    }

    private fun checkIndexes(c: Connection) {
        fun absent(sql: String, description: String) {
            ensure(c.value("$sql LIMIT 1") == null,Code.INTEGRITY) { description }
        }
        absent("""SELECT 1 FROM objects o WHERE NOT EXISTS (SELECT 1 FROM refs r WHERE r.hash=o.hash)""",
            "Registered object without an owner")
        absent("""SELECT 1 FROM requests q LEFT JOIN proofs p ON p.project=q.project AND p.hash=q.proof
            LEFT JOIN revisions r ON r.project=q.project AND r.hash=q.result
            WHERE (q.state='PUBLISHED' AND (r.hash IS NULL OR p.accepted IS NOT 1 OR q.proof IS NOT r.proof OR
                   q.base IS NOT r.parent)) OR (q.state='REJECTED' AND p.accepted IS NOT 0)""",
            "Incorrect request result")
        absent("""SELECT 1 FROM revisions r LEFT JOIN audit a ON r.project=a.project AND r.manifest=a.subject
            AND a.action='publish' WHERE a.hash IS NULL""","Missing publication event")
        absent("""SELECT 1 FROM memory m LEFT JOIN proofs p ON m.project=p.project AND m.provenance=p.hash
            WHERE (m.trust='VERIFIED' AND p.accepted IS NOT 1) OR (m.trust='REJECTED' AND p.accepted IS NOT 0)
            OR m.trust NOT IN ('VERIFIED','REJECTED','OBSERVED')
            OR NOT EXISTS (SELECT 1 FROM refs r WHERE r.project=m.project AND r.hash=m.provenance)""",
            "Incorrect memory trust or provenance")
        absent("""SELECT 1 FROM memory_technology t WHERE NOT EXISTS (
            SELECT 1 FROM refs r WHERE r.project=t.project AND r.hash=t.manifest)""",
            "Unknown memory technology")
        absent("""SELECT 1 FROM memory m LEFT JOIN memory_search f ON f.rowid=m.id
            WHERE f.title IS NOT m.title OR f.body IS NOT m.body""","Missing or stale memory search record")
        absent("""SELECT 1 FROM memory_search f LEFT JOIN memory m ON m.id=f.rowid WHERE m.id IS NULL""",
            "Unowned search record")
        absent("""SELECT 1 FROM experiments x LEFT JOIN proofs p ON p.project=x.project AND p.hash=x.proof
            LEFT JOIN refs r ON r.project=x.project AND r.owner=x.result AND r.name='measurement'
            WHERE p.revision IS NOT x.revision OR r.hash IS NOT x.result""","Incorrect experiment reference")
        absent("""SELECT 1 FROM refs r LEFT JOIN proofs p ON p.project=r.project AND p.hash=r.owner
            WHERE p.hash IS NULL AND (r.hash<>r.owner OR r.name NOT IN ('experiment','measurement'))""",
            "Unknown artifact owner")
    }

    override fun close() = maintenance.write { try { db.close() } finally { workspace.close() } }
}
