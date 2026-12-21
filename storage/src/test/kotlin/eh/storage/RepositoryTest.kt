package eh.storage

import eh.kernel.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.*

private val policies = PolicySource { _, mode -> Policy(mode, listOf("nonempty")) }
private const val quota = 32L * 1024 * 1024

private fun Repository.fixture(project: String, base: String?, value: String): Revision {
    val spec = Artifact("source", cas.put(value), "text/plain", "text", true)
    val tech = Artifact("tech", cas.put("utf8"), "text/plain", "technology", true)
    val graph = cas.graph(Graph(listOf(
        Vertex("root", "module", "root"), Vertex("branch", "child", "entry"),
        Vertex("leaf", "parameter", value.ifEmpty { "empty" })
    ), listOf(Edge("root", "contains", "branch"), Edge("branch", "contains", "leaf"),
        Edge("leaf", "uses", "root"))))
    return Revision(project, base, "test", Technology("example", "1", tech.blob.hash), listOf(graph, spec, tech),
        listOf(Transformation(listOf("source"), graph.name, "index", "1", Fidelity.PROJECTION, listOf("utf8"), listOf("format"))))
}

private fun Repository.verifier() = Verifier { rev, policy ->
    val size = cas.text(rev.artifact("source").blob).length
    val proof = Artifact("count", cas.put("length=$size"), "text/plain", "evidence")
    val check = Check("nonempty", if (size > 0) Outcome.PASS else Outcome.FAIL, "jvm", "17", buildJsonObject {},
        if (size > 0) emptyList() else listOf(Diagnostic("empty", "Empty source", Severity.ERROR)), listOf(proof),
        observation = "length=$size")
    Evidence(rev.hash(), rev.artifacts.associate { it.name to it.blob.hash }, rev.technology, policy, policy.hash(), listOf(check))
}

private fun Repository.publish(token: String, value: String, base: String? = null, block: () -> Unit = {}) =
    mutate("demo", base, token, sha256(value), Mode.STANDARD, verifier()) {
        block()
        fixture("demo", base, value)
    }

/** Runs only in the child JVM created by the fault-injection test. */
object CrashChild {
    @JvmStatic fun main(args: Array<String>) {
        Repository(Path.of(args[0]), quota, policies, { if (it.name == args[1]) Runtime.getRuntime().halt(73) }).use {
            it.publish("second", "after", args[2])
        }
        error("Crash point was not reached")
    }
}

class RepositoryTest {
    @TempDir lateinit var root: Path

    @Test fun completeProofPagesIncludeTiesDetachedFailuresAndStableContinuation() {
        Repository(root, quota, policies).use { r ->
            r.open("demo")
            r.open("other")
            val first = r.publish("first", "one")
            val all = mutableSetOf(first.proof)
            val bad = mutableSetOf<String>()
            repeat(37) { i ->
                val ev = r.check("demo", first.revision, Mode.STANDARD, Verifier { revision, policy ->
                    val base = r.verifier().verify(revision, policy)
                    val original = base.checks.single().copy(version = "run-$i")
                    val check = if (i % 9 == 0) original else original.copy(status=Outcome.FAIL,
                        findings=listOf(Diagnostic("CONSTRAINT","Rejected run $i",Severity.ERROR)))
                    base.copy(checks = listOf(check))
                })
                all += ev.hash()
                if (!ev.accepted()) bad += ev.hash()
            }
            // Timestamps can coincide even when no queries are concurrent.
            r.db.write { c -> c.change("UPDATE proofs SET created=7") }
            val page = r.proofPage("demo", null, null, false, 4)
            assertEquals(first.revision, page.revision)
            assertEquals(first.proof, page.publicationProof)
            assertEquals(all.sorted().take(4), page.entries.map { it.proof })
            assertEquals(page.entries.last().proof, page.nextBefore)
            val next = r.publish("next", "two", first.revision)
            val more = r.proofPage("demo", null, page.nextBefore, false, 100)
            assertEquals(first.revision, more.revision)
            assertEquals(all.sorted().drop(4), more.entries.map { it.proof })
            assertNull(more.nextBefore)
            val rejected = r.proofPage("demo", first.revision, null, true, 100).entries
            assertEquals(bad.sorted(), rejected.map { it.proof })
            assertTrue(rejected.all { !it.accepted && it.statuses.getValue("nonempty") == Outcome.FAIL })
            for (p in listOf("other","demo")) {
                val wrong = assertThrows(HarnessFailure::class.java) {
                    r.proofPage(p, next.revision, page.nextBefore, false, 1)
                }
                assertEquals(Code.NOT_FOUND, wrong.code)
            }
            assertThrows(HarnessFailure::class.java) { r.proofPage("demo", null, first.proof, true, 1) }
            val error = assertThrows(HarnessFailure::class.java) { r.publish("refused", "", next.revision) }
            val proof = error.details!!.getValue("proof").jsonPrimitive.content
            val detached = r.proofPage("demo", r.evidence("demo",proof).revision, null, true, 1)
            assertEquals(proof, detached.entries.single().proof)
            assertNull(detached.publicationProof)
            r.db.write { c -> c.change("UPDATE proofs SET accepted=0 WHERE hash=?",next.proof) }
            assertEquals(Code.INTEGRITY, assertThrows(HarnessFailure::class.java) {
                r.proofPage("demo", next.revision, null, false, 1)
            }.code)
        }
    }

    @Test fun migrationPreservesV1History() {
        val head = Repository(root,quota,policies).use { r ->
            r.open("demo")
            val first = r.publish("first","one")
            val next = r.publish("second","two",first.revision)
            r.db.write { c ->
                listOf("vertices_added","vertices_removed","edges_added","edges_removed").forEach { index ->
                    c.change("DROP INDEX $index")
                }
                c.change("PRAGMA user_version=1")
            }
            next
        }
        Repository(root,quota,policies).use { r ->
            assertEquals(head,r.publication("demo"))
            assertEquals("3",r.db.read { it.value("PRAGMA user_version") })
            assertEquals(listOf("branch","leaf","root"),r.graph.changes("demo",0,2,10))
            assertEquals(listOf("leaf"),r.graph.changes("demo",1,2,10))
            assertEquals(emptyList<String>(),r.graph.changes("demo",2,2,10))
            assertEquals(2L,r.integrity().revisions)
        }
    }

    @Test fun sparseUpdatesRollbackReplayAndRestore() {
        Repository(root,quota,policies).use { r ->
            r.open("demo")
            val first = r.publish("first","one")
            fun patch(base: Publication, token: String, edit: GraphEdit): Publication =
                r.mutate("demo",base.revision,token,Canonical.hash(edit),Mode.STANDARD,r.verifier()) {
                    val body = r.fixture("demo",base.revision,token)
                    body.copy(artifacts = listOf(r.cas.graphEdit(edit)) + body.artifacts.drop(1))
                }
            val blob = r.revision("demo").artifact("graph.ehg").blob
            val change = GraphEdit(blob,listOf(Vertex("leaf","parameter","two")), emptyList(),emptyList(),emptyList())
            val second = patch(first,"two",change)
            r.checkpoint("demo","edited",second.revision)
            val delta = r.revision("demo").artifact("graph.ehg").blob
            val wrongBase = assertThrows(HarnessFailure::class.java) { patch(second,"badbase",change) }
            assertEquals(Code.INTEGRITY,wrongBase.code)
            val bad = change.copy(base=delta,connect=listOf(Edge("leaf","uses","absent")))
            assertThrows(HarnessFailure::class.java) { patch(second,"dangling",bad) }
            assertEquals(second.revision,r.head("demo").revision)
            val orphan = change.copy(base=delta,put=emptyList(),remove=listOf("branch"))
            assertThrows(HarnessFailure::class.java) { patch(second,"orphan",orphan) }
            val third = r.publish("third","three",second.revision)
            r.restore("demo",third.revision,"edited","restore",Mode.STANDARD,r.verifier())
            fun labels() = (1L..4L).map { seq -> r.graph.list("demo",seq,"parameter").single().label }
            val expected = listOf("one","two","three","two")
            assertEquals(expected,labels())
            assertEquals(4L,r.rebuild("demo"))
            assertEquals(expected,labels())
            assertEquals(4L,r.integrity().revisions)
        }
    }

    @Test fun differentialTraversalAndDelta() {
        val rng = kotlin.random.Random(2026)
        Repository(root,quota,policies).use { r ->
            r.open("demo")
            val nodes = List(48) { Vertex("n$it","test","node$it") }
            var old = Graph(nodes,emptyList())
            var ref = r.cas.graph(old).blob
            assertEquals(old.snapshotHash(),ref.hash)
            r.db.write { r.graph.apply(it,"demo",1,ref) }
            for (seq in 2L..31L) {
                val edges = List(90) { Edge("n${rng.nextInt(nodes.size)}","flow","n${rng.nextInt(nodes.size)}") }.distinct()
                val graph = Graph(nodes,edges)
                val file = r.cas.graphEdit(GraphEdit.between(ref,old,graph)!!)
                r.db.write { r.graph.applyEdit(it,"demo",seq,ref,file) }
                for (dir in listOf(Direction.IN,Direction.OUT)) {
                    val start = nodes.random(rng).id
                    val reachable = mutableSetOf(start)
                    do {
                        val before = reachable.size
                        for (edge in edges) {
                            if (dir == Direction.OUT && edge.source in reachable) reachable += edge.target
                            if (dir == Direction.IN && edge.target in reachable) reachable += edge.source
                        }
                    } while (before != reachable.size)
                    val walk = r.graph.traverse("demo",seq,start,direction=dir,relation="flow",maxDepth=64,limit=128)
                    assertFalse(walk.truncated)
                    assertEquals(reachable,walk.vertices.map { it.id }.toSet())
                }
                old = graph
                ref = file.blob
            }
        }
    }

    @Test fun historyRecoveryAndGraph() {
        lateinit var first: Publication
        lateinit var second: Publication
        Repository(root, quota, policies).use { repo ->
            repo.open("demo")
            assertEquals("wal", repo.db.read { it.value("PRAGMA journal_mode") })
            assertEquals("1", repo.db.read { it.value("PRAGMA foreign_keys") })
            first = repo.publish("first", "one")
            assertEquals(first, repo.publish("first", "one") { fail("Unexpected reexecution") })
            assertEquals(Code.CONFLICT, assertThrows(HarnessFailure::class.java) { repo.publish("first", "two") }.code)
            repo.checkpoint("demo", "start", first.revision)
            second = repo.publish("second", "two", first.revision)
            assertEquals(setOf("graph.ehg", "source"), repo.compare("demo", first.revision, second.revision).keys)
            assertEquals(listOf("leaf"), repo.graph.changes("demo", 1, 2, 10))
            assertEquals(listOf("root","branch","leaf"), repo.graph.traverse("demo", 1, "root", "leaf").path)
            assertEquals(listOf("leaf","branch","root"), repo.graph.traverse("demo", 2, "leaf", "root", Direction.IN).path)
            assertEquals(listOf("root","branch","leaf","root"), repo.graph.cycle("demo", 1, "root").first)
            assertTrue(repo.graph.cycle("demo", 1, "root", "contains").first.isEmpty())
            assertTrue(repo.graph.cycle("demo", 1, "root", budget = 1).second)
            assertEquals("one", repo.graph.list("demo", 1, "parameter").single().label)
            assertEquals("two", repo.graph.list("demo", 2, "parameter").single().label)
            assertEquals(2, repo.memory.search("demo", "nonempty").size)
            assertEquals(0, repo.memory.search("demo", "nonempty", Technology("example", "2", sha256("t"))).size)
            val tech = repo.revision("demo").technology
            assertEquals(2,repo.memory.search("demo","nonempty",tech).size)
            assertTrue(repo.memory.search("demo","nonempty",tech.copy(manifest=sha256("different bytes"))).isEmpty())
            assertEquals(2L, repo.rebuild("demo"))
            assertEquals("one", repo.graph.list("demo", 1, "parameter").single().label)
            repo.open("separate")
            assertEquals(Code.NOT_FOUND, assertThrows(HarnessFailure::class.java) { repo.reference("separate", first.proof) }.code)
            val orphan = repo.cas.put("lost response")
            assertEquals(1, repo.collect().first)
            assertEquals(1, repo.collect(false).first)
            assertThrows(HarnessFailure::class.java) { repo.cas.verify(orphan) }
        }
        Repository(root, quota, policies).use { repo ->
            assertEquals(second, repo.publication("demo"))
            val pub = repo.restore("demo", second.revision, "start", "restore", Mode.STANDARD, repo.verifier())
            assertEquals(first.revision, repo.revision("demo").restoredFrom)
            assertEquals(second.revision, repo.revision("demo").parent)
            assertEquals(3L, pub.sequence)
            assertEquals(3L, repo.integrity().revisions)
            assertEquals("one", repo.graph.list("demo", 3, "parameter").single().label)
        }
    }

    @Test fun aSharedBlobCannotReplaceMissingProofOwnership() {
        Repository(root,quota,policies).use { r ->
            r.open("demo")
            val pub = r.publish("first","value")
            val detached = r.check("demo",pub.revision,Mode.RESEARCH,r.verifier())
            val shared = detached.checks.single().artifacts.single().blob
            r.db.write { c ->
                assertEquals(1,c.change("DELETE FROM refs WHERE owner=? AND name='nonempty/count'",detached.hash()))
            }
            assertEquals(shared,r.reference("demo",shared.hash))
            assertEquals(pub.proof,r.evidence("demo",pub.proof).hash())
            assertEquals(Code.INTEGRITY,assertThrows(HarnessFailure::class.java) {
                r.evidence("demo",detached.hash())
            }.code)
            assertEquals(Code.INTEGRITY,assertThrows(HarnessFailure::class.java) { r.integrity() }.code)
        }
    }

    @Test fun checksIndexedModeVerdictAndMemoryAgainstTheEvidence() {
        Repository(root,quota,policies).use { r ->
            r.open("demo")
            val pub = r.publish("first","value")
            r.db.write { it.change("UPDATE proofs SET mode='QUICK' WHERE hash=?",pub.proof) }
            assertEquals(Code.INTEGRITY,assertThrows(HarnessFailure::class.java) { r.integrity() }.code)
            r.db.write { it.change("UPDATE proofs SET mode='STANDARD',accepted=0 WHERE hash=?",pub.proof) }
            assertEquals(Code.INTEGRITY,assertThrows(HarnessFailure::class.java) { r.publish("first","value") }.code)
            r.db.write { it.change("UPDATE proofs SET accepted=1 WHERE hash=?",pub.proof) }
            assertEquals(1L,r.integrity().revisions)
            r.db.write { it.change("UPDATE memory SET trust='REJECTED' WHERE provenance=?",pub.proof) }
            assertEquals(Code.INTEGRITY,assertThrows(HarnessFailure::class.java) { r.integrity() }.code)
        }
    }

    @Test fun everyMandatoryOutcomeExceptPassPreventsPublication() {
        Repository(root,quota,policies).use { r ->
            r.open("demo")
            val pub = r.publish("first","value")
            for (status in Outcome.entries.filterNot { it == Outcome.PASS }) {
                val verifier = Verifier { input,policy ->
                    val ev = r.verifier().verify(input,policy)
                    val result = ev.checks.single().copy(status=status,
                        findings=listOf(Diagnostic("nonpassing",status.name,Severity.ERROR)))
                    ev.copy(checks=listOf(result))
                }
                val failure = assertThrows(HarnessFailure::class.java) {
                    r.mutate("demo",pub.revision,"case-$status",sha256(status.name),Mode.STANDARD,verifier) {
                        r.fixture("demo",pub.revision,"input-$status")
                    }
                }
                assertEquals(Code.VERIFICATION_FAILED,failure.code)
                val ev = r.evidence("demo",failure.details!!.getValue("proof").jsonPrimitive.content)
                assertFalse(ev.accepted())
                assertEquals(status,ev.checks.single().status)
                assertEquals(pub.revision,r.head("demo").revision)
            }
            assertEquals(6L,r.integrity().proofs)
        }
    }

    @Test fun rejectedCannotAdvanceOrWeaken() {
        Repository(root, quota, policies).use { repo ->
            repo.open("demo")
            val good = repo.publish("first", "ok")
            repeat(2) {
                val failure = assertThrows(HarnessFailure::class.java) { repo.publish("bad", "", good.revision) }
                assertEquals(Code.VERIFICATION_FAILED, failure.code)
                assertFalse(repo.evidence("demo", failure.details!!["proof"]!!.jsonPrimitive.content).accepted())
            }
            assertEquals(1, repo.memory.search("demo", kind = MemoryKind.FAILURE).size)
            val wrong = Verifier { rev, _ -> repo.verifier().verify(rev, Policy(Mode.QUICK, listOf("nonempty"))) }
            assertEquals(Code.INTEGRITY, assertThrows(HarnessFailure::class.java) {
                repo.mutate("demo", good.revision, "lie", sha256("a"), Mode.STANDARD, wrong) {
                    repo.fixture("demo", good.revision, "a")
                }
            }.code)
            assertEquals(Code.POLICY, assertThrows(HarnessFailure::class.java) {
                repo.mutate("demo", good.revision, "sign", sha256("x"), Mode.SIGN_OFF, repo.verifier()) { error("input mutated") }
            }.code)
            assertTrue(repo.check("demo", good.revision, Mode.SIGN_OFF, repo.verifier()).accepted())
            assertEquals(good, repo.publication("demo"))
            assertEquals(1L, repo.integrity().revisions)
        }
    }

    @Test fun twoWritersOneBase() {
        Repository(root, quota, policies).use { repo ->
            repo.open("demo")
            val first = repo.publish("first", "before")
            val gate = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results = (1..2).map { i ->
                    pool.submit(Callable {
                        try {
                            repo.publish("writer$i", "v$i", first.revision) { gate.await(15, TimeUnit.SECONDS) }
                            "PUBLISHED"
                        } catch (e: HarnessFailure) { e.code.name }
                    })
                }.map { it.get(30, TimeUnit.SECONDS) }.sorted()
                assertEquals(listOf("CONFLICT", "PUBLISHED"), results)
                assertEquals(2L, repo.integrity().revisions)
            } finally { pool.shutdownNow() }
        }
    }

    @Test fun processDeathBeforeAndAfterCommit() {
        Phase.entries.forEach { point ->
            val dir = root.resolve(point.name)
            val base = Repository(dir, quota, policies).use {
                it.open("demo")
                it.publish("first", "before").revision
            }
            val child = ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx192m", "-Djava.io.tmpdir=$dir", "-cp", System.getProperty("test.classpath"),
                CrashChild::class.java.name, dir.toString(), point.name, base)
                .redirectErrorStream(true).redirectOutput(dir.resolve("log").toFile()).start()
            try {
                assertTrue(child.waitFor(90, TimeUnit.SECONDS))
                assertEquals(73, child.exitValue(), Files.readString(dir.resolve("log")))
            } finally { child.destroyForcibly() }
            Repository(dir, quota, policies).use { repo ->
                val committed = point == Phase.AFTER_COMMIT
                assertEquals(if (committed) 2L else 1L, repo.integrity().revisions)
                val result = repo.publish("second", "after", base) { assertFalse(committed) }
                assertEquals(2L, result.sequence)
                assertEquals(base, repo.revision("demo").parent)
                repo.collect(false)
                assertEquals(2L, repo.integrity().revisions)
            }
        }
    }

    @Test fun corruptionAndWorkspaceBoundaries() {
        Repository(root, quota, policies).use { repo ->
            assertThrows(HarnessFailure::class.java) { Repository(root, quota, policies).close() }
            listOf("../oops", "x/../y", "/absolute", "a\\b", "C:/users", "a//b").forEach { path ->
                assertThrows(HarnessFailure::class.java) { repo.workspace.inside(path) }
            }
            if (root.fileSystem.supportedFileAttributeViews().contains("posix")) {
                Files.createSymbolicLink(root.resolve("imports/trap"), root.resolve("harness.sqlite"))
                assertThrows(HarnessFailure::class.java) { repo.workspace.importBytes("trap", 1024) }
            }
            repo.open("demo")
            val pub = repo.publish("one", "before")
            val source = repo.revision("demo").artifact("source").blob
            assertArrayEquals("efo".toByteArray(), repo.cas.range(source, 1, 3))
            val path = root.resolve("objects/${source.hash.take(2)}/${source.hash}")
            Files.writeString(path, "beforX")
            assertEquals(Code.INTEGRITY, assertThrows(HarnessFailure::class.java) { repo.cas.range(source, 0, 1) }.code)
            assertThrows(HarnessFailure::class.java) { repo.integrity() }
            assertThrows(HarnessFailure::class.java) { repo.publish("one", "before") }
            Files.writeString(path, "")
            assertThrows(HarnessFailure::class.java) { repo.publish("two", "after", pub.revision) }
            assertEquals(pub, repo.publication("demo"))
        }
    }

    @Test fun refusedWorkspaceReleasesLeaseAndRejectsAliases() {
        val dir = root.resolve("state")
        val sentinel = Files.writeString(root.resolve("sentinel"),"unchanged")
        Workspace(dir).use { ws ->
            if ("posix" in root.fileSystem.supportedFileAttributeViews()) {
                assertEquals("rwx------",java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(ws.root)))
            }
        }
        Files.delete(dir.resolve("staging"))
        Files.createFile(dir.resolve("staging"))
        assertEquals(Code.POLICY,assertThrows(HarnessFailure::class.java) { Workspace(dir).close() }.code)
        Files.delete(dir.resolve("staging"))
        Workspace(dir).use { ws ->
            if ("unix" in dir.fileSystem.supportedFileAttributeViews()) {
                val alias = Files.createLink(ws.inbox.resolve("alias"),sentinel)
                assertEquals(Code.POLICY,assertThrows(HarnessFailure::class.java) { ws.importBytes("alias",64) }.code)
                Files.delete(alias)
                val cas = Cas(ws,quota)
                val blob = cas.put("content")
                val ref = ws.objects.resolve(blob.hash.take(2)).resolve(blob.hash)
                Files.createLink(root.resolve("additional"),ref)
                assertEquals(Code.POLICY,assertThrows(HarnessFailure::class.java) { cas.verify(blob) }.code)
                Files.delete(root.resolve("additional"))
                cas.verify(blob)
            }
        }
        if ("unix" in dir.fileSystem.supportedFileAttributeViews()) {
            Files.delete(dir.resolve("owner.lock"))
            for (file in listOf("owner.lock","harness.sqlite","harness.sqlite-wal","harness.sqlite-shm","harness.sqlite-journal")) {
                val alias = Files.createLink(dir.resolve(file),sentinel)
                assertEquals(Code.POLICY,assertThrows(HarnessFailure::class.java) { Repository(dir,quota,policies).close() }.code)
                Files.delete(alias)
                assertEquals("unchanged",Files.readString(sentinel))
            }
        }
        Repository(dir,quota,policies).use { assertEquals(0L,it.open("recovered").sequence) }
    }

    @Test fun quotaAndInterruptedStaging() {
        Workspace(root).use { ws ->
            val cas = Cas(ws, 20)
            assertThrows(HarnessFailure::class.java) { cas.put(ByteArray(21)) }
            assertThrows(IllegalStateException::class.java) { cas.stream { it.write(1); error("interrupted write") } }
            assertEquals(0L, cas.used)
            assertEquals(0L, Files.list(ws.staging).use { it.count() })
        }
    }
}
