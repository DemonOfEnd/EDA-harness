package eh.execution

import eh.kernel.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ExchangeTest {
    @TempDir lateinit var root: Path
    private val job = WorkItem(sha256("ticket"),"thermal-steady","1","solve","study")
    private fun private(path: Path, permissions: String): Path = path.also {
        if ("posix" in it.fileSystem.supportedFileAttributeViews())
            Files.setPosixFilePermissions(it,PosixFilePermissions.fromString(permissions))
    }
    private fun folder() = private(Files.createDirectory(root.resolve("queue")),"rwx------")
    private fun secret(name: String = "operator.key", value: Byte = 42) =
        private(Files.write(root.resolve(name),ByteArray(32) { value }),"rw-------")
    private fun reject(code: Code, body: () -> Unit) =
        assertEquals(code,assertThrows(HarnessFailure::class.java,body).code)

    @Test fun permitsOnlyPrivateOperatorKeysAndIndependentPaths() {
        val dir = folder()
        val key = secret()
        reject(Code.POLICY) { FileExchange(dir,secret("queue/secret")) }
        reject(Code.POLICY) { FileExchange(dir,Files.createSymbolicLink(root.resolve("alias"),key)) }
        reject(Code.POLICY) { FileExchange(Files.createSymbolicLink(root.resolve("mirror"),dir),key) }
        if ("posix" in key.fileSystem.supportedFileAttributeViews()) {
            reject(Code.POLICY) { FileExchange(dir,private(key,"rw-r--r--")) }
            reject(Code.POLICY) { FileExchange(private(dir,"rwxr-xr-x"),private(key,"rw-------")) }
        }
        reject(Code.POLICY) { FileExchange(private(dir,"rwx------"),Files.write(key,ByteArray(33))) }
    }

    @Test fun interruptsAndRetriesWithoutDuplicatingOrConfusingResults() {
        val dir = folder()
        val key = secret()
        val queue = FileExchange(dir,key)
        val id = queue.submit(job)
        assertEquals(id,queue.submit(job))
        assertEquals(1,Files.list(dir).use { it.count() })
        reject(Code.POLICY) { queue.serveOne({ false }) { _,_ -> error("disallowed") } }
        assertThrows(IOException::class.java) {
            queue.serveOne({ true }) { _,_ -> throw IOException("worker stopped") }
        }
        assertNull(queue.result(id))
        val peer = FileExchange(dir,key)
        assertTrue(peer.serveOne({ it == job }) { item, cancel ->
            assertFalse(cancel())
            item.input.uppercase()
        })
        assertFalse(queue.serveOne({ true }) { _,_ -> error("duplicate") })
        assertEquals(Delivery(id,"STUDY"),queue.result(id))
        assertEquals(id,queue.submit(job))
        val other = queue.submit(job.copy(ticket=sha256("other")))
        Files.copy(dir.resolve("$id.result"),dir.resolve("$other.result"))
        reject(Code.INTEGRITY) { queue.result(other) }
        queue.cancel(id)
        queue.cancel(id)
        assertTrue(peer.cancelled(id))
        reject(Code.CANCELLED) { peer.result(id) }
    }

    @Test fun rejectsWrongKeyTruncatedPacketsLinksAndPayloadMismatches() {
        val dir = folder()
        val queue = FileExchange(dir,secret())
        val id = queue.submit(job)
        val wrong = FileExchange(dir,secret("wrong",9))
        reject(Code.INTEGRITY) { wrong.serveOne({ true }) { _,_ -> error("untrusted request") } }
        reject(Code.INTEGRITY) { job.copy(input="changed") }
        reject(Code.INTEGRITY) { Delivery(id,"bad",sha256("good")) }
        reject(Code.INVALID_INPUT) { queue.result("../secret") }
        val file = dir.resolve("$id.result")
        Files.writeString(file,"partial")
        reject(Code.INTEGRITY) { queue.result(id) }
        Files.write(file,ByteArray(384*1024+1))
        reject(Code.INTEGRITY) { queue.result(id) }
        Files.delete(file)
        Files.createSymbolicLink(file,dir.resolve("$id.request"))
        reject(Code.POLICY) { queue.result(id) }
    }

    @Test fun leaseExcludesConcurrentWorkersAndCancellationWins() {
        val dir = folder()
        val key = secret()
        val queue = FileExchange(dir,key)
        val id = queue.submit(job)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = java.util.concurrent.CompletableFuture<Boolean>()
        val first = thread(isDaemon=true) {
            try {
                result.complete(queue.serveOne({ true }) { _,cancel ->
                    entered.countDown()
                    assertTrue(release.await(10,TimeUnit.SECONDS))
                    assertTrue(cancel())
                    "late"
                })
            } catch (e: Throwable) { result.completeExceptionally(e) }
        }
        try {
            assertTrue(entered.await(10,TimeUnit.SECONDS))
            val peer = FileExchange(dir,key)
            assertFalse(peer.serveOne({ true }) { _,_ -> error("duplicate solve") })
            peer.cancel(id)
        } finally { release.countDown() }
        assertFalse(result.get(10,TimeUnit.SECONDS))
        first.join(1000)
        assertFalse(Files.exists(dir.resolve("$id.result")))
        assertFalse(queue.serveOne({ true }) { _,_ -> error("cancelled") })
    }
}
