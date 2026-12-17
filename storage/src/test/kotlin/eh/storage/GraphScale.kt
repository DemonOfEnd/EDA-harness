package eh.storage

import eh.kernel.*
import kotlinx.serialization.json.*
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path

/** Separate local workload. A real SQLite temporal index with two generated snapshots and independent queries. */
object GraphScale {
    @JvmStatic fun main(args: Array<String>) {
        val n = args.first().toInt()
        require(n in 1_000..5_000_000)
        val parent = Path.of(args[1]).toAbsolutePath().normalize()
        Files.createDirectories(parent)
        val root = Files.createTempDirectory(parent,"graph-$n-")
        val disk = Files.getFileStore(root).usableSpace
        require(disk > 4096L * n + 4L * 1024 * 1024 * 1024)
        val heap = ManagementFactory.getMemoryMXBean()
        var sampled = 0L
        fun sample() { sampled = maxOf(sampled,heap.heapMemoryUsage.used) }
        val measurements = linkedMapOf<String,JsonElement>()
        fun <T> timed(tag: String, f: () -> T): T {
            val start = System.nanoTime()
            val value = f()
            val ms = (System.nanoTime()-start) / 1e6
            sample()
            measurements["${tag}Ms"] = JsonPrimitive(ms)
            System.err.println("$n $tag $ms ms")
            return value
        }
        fun id(i: Int) = "n" + i.toString().padStart(7,'0')
        val block = 64
        val last = id(n-1)
        val quota = 1024L*n
        Repository(root,quota,PolicySource { _,_ -> error("Index-only benchmark") }).use { repo ->
            repo.open("scale")
            fun snapshot(second: Boolean) = repo.cas.graph(
                (0 until n).asSequence().map { i ->
                    if (i % 8192 == 0) sample()
                    Vertex(id(i),if (i % block == 0) "module" else "instance",if (second && i == n-1) "resized" else "cell$i")
                },
                (1 until n).asSequence().map { i ->
                    val src = if (second && i == n-1) i-2 else i-1
                    Edge(id(src),"drives",id(i))
                })
            val first = timed("firstSnapshot") { snapshot(false) }
            val delta = timed("index") { repo.db.write { repo.graph.apply(it,"scale",1,first.blob) } }
            check(delta == GraphDelta(n,0,n-1,0))
            check(repo.graph.counts("scale",1).values.sum() == n.toLong())
            val second = timed("secondSnapshot") { snapshot(true) }
            val update = timed("delta") { repo.db.write { repo.graph.apply(it,"scale",2,second.blob) } }
            check(update == GraphDelta(1,1,1,1))
            val diff = timed("changes") { repo.graph.changes("scale",1,2,10) }
            check(diff == (n-3 until n).map(::id))
            for (seq in 1L..2L) {
                val traversal = timed("path$seq") {
                    repo.graph.traverse("scale",seq,id(n-32),last,Direction.OUT,"drives",32,64)
                }
                check(traversal.path == (n-32 until n).filter { seq == 1L || it != n-2 }.map(::id))
                check(traversal.vertices.single { it.id == last }.label == if (seq == 1L) "cell${n-1}" else "resized")
            }
            var base = second.blob
            val durations = (3L..52L).map { seq ->
                val begin = System.nanoTime()
                val reverse = seq % 2 == 1L
                val old = Edge(id(n-2),"drives",last)
                val new = Edge(id(n-3),"drives",last)
                val change = GraphEdit(base,listOf(Vertex(last,"instance",if (reverse) "cell${n-1}" else "resized")),
                    emptyList(),listOf(if (reverse) old else new),listOf(if (reverse) new else old))
                val file = repo.cas.graphEdit(change)
                val deltaResult = repo.db.write { repo.graph.applyEdit(it,"scale",seq,base,file) }
                val time = (System.nanoTime() - begin)/1e6
                check(deltaResult == GraphDelta(1,1,1,1))
                val local = repo.graph.traverse("scale",seq,last,direction=Direction.IN,relation="drives",maxDepth=1,limit=3)
                check(local.vertices.first { it.id == last }.label == change.put.single().label)
                check(local.edges == change.connect)
                base = file.blob
                time
            }.sorted()
            measurements["sparseP50Ms"] = JsonPrimitive(durations[24])
            measurements["sparseP95Ms"] = JsonPrimitive(durations[47])
            measurements["lastEditBytes"] = JsonPrimitive(base.bytes)
            val timings = (0 until 50).map { i ->
                val base = (i.toLong() * 15485863L % (n-66)).toInt()
                val start = System.nanoTime()
                val walk = repo.graph.traverse("scale",2,id(base),id(base+16),Direction.OUT,"drives",20,64)
                check(walk.path == (base..base+16).map(::id))
                (System.nanoTime()-start)/1e6
            }.sorted()
            measurements["path16P50Ms"] = JsonPrimitive(timings[24])
            measurements["path16P95Ms"] = JsonPrimitive(timings[47])
            measurements["vertices"] = JsonPrimitive(n)
            measurements["edges"] = JsonPrimitive(n-1)
            measurements["snapshotBytes"] = JsonPrimitive(first.blob.bytes)
            measurements["secondHash"] = JsonPrimitive(second.blob.hash)
            measurements["heapLimitBytes"] = JsonPrimitive(Runtime.getRuntime().maxMemory())
            measurements["sampledHeapHighBytes"] = JsonPrimitive(sampled)
            repo.db.flush()
            check(repo.db.read { it.value("PRAGMA quick_check") } == "ok")
        }
        measurements["databaseBytes"] = JsonPrimitive(Files.size(root.resolve("harness.sqlite")))
        measurements["verified"] = JsonPrimitive(true)
        val report = Canonical.render(JsonObject(measurements))
        Files.writeString(root.resolve("report.json"),report+"\n")
        println(report)
    }
}
