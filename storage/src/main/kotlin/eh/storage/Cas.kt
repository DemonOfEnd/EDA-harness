package eh.storage

import eh.kernel.*
import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/** Immutable objects. Object upload precedes the metadata transaction. */
class Cas(private val workspace: Workspace, val quota: Long) {
    private val occupied = AtomicLong(0)
    val used: Long get() = occupied.get()

    init {
        ensure(quota > 0) { "CAS quota must be positive" }
        walk { _, file -> occupied.addAndGet(Files.size(file)) }
    }

    private fun locate(hash: String): Path = workspace.inside("objects/${validHash(hash).take(2)}/$hash")

    fun put(bytes: ByteArray) = stream { it.write(bytes) }
    fun put(text: String) = put(text.toByteArray())
    fun put(path: Path) = stream { out -> Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.copyTo(out) } }
    inline fun <reified T> json(value: T) = put(Canonical.text(value))

    fun stream(produce: (OutputStream) -> Unit): Blob {
        val temp = Files.createTempFile(workspace.directory("staging"), "put-", ".tmp")
        var reserved = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            FileOutputStream(temp.toFile()).use { file ->
                val out = object : FilterOutputStream(DigestOutputStream(BufferedOutputStream(file), digest)) {
                    private fun reserve(n: Int) {
                        ensure(n >= 0) { "Negative length" }
                        val size = occupied.addAndGet(n.toLong())
                        reserved += n
                        ensure(size <= quota, Code.RESOURCE_LIMIT) { "CAS quota exceeded, including staged data" }
                    }
                    override fun write(b: Int) { reserve(1); out.write(b) }
                    override fun write(b: ByteArray, off: Int, len: Int) { reserve(len); out.write(b, off, len) }
                    override fun close() = flush()
                }
                produce(out)
                out.flush()
                file.fd.sync()
            }
            val blob = Blob(digest.digest().hex(), reserved)
            val dir = workspace.directory("objects/${blob.hash.take(2)}")
            val target = locate(blob.hash)
            synchronized(this) {
                if (Files.exists(target, NOFOLLOW_LINKS)) {
                    verify(blob)
                } else {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
                    reserved = 0
                    syncDirectory(dir)
                    syncDirectory(workspace.objects)
                }
            }
            return blob
        } finally {
            occupied.addAndGet(-reserved)
            Files.deleteIfExists(temp)
        }
    }

    private fun syncDirectory(dir: Path) {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            FileChannel.open(dir, READ).use { it.force(true) }
        }
    }

    /** Verification completes even if the caller requests only a prefix. */
    fun <T> read(blob: Blob, consume: (InputStream) -> T): T {
        val file = locate(blob.hash)
        ensure(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == blob.bytes, Code.INTEGRITY) {
            "Missing or truncated object ${blob.hash}"
        }
        workspace.requireSingleLink(file)
        val digest = MessageDigest.getInstance("SHA-256")
        return DigestInputStream(Files.newInputStream(file, READ, NOFOLLOW_LINKS).buffered(), digest).use { input ->
            val result = consume(object : FilterInputStream(input) {
                override fun close() = Unit
                override fun markSupported() = false
                override fun reset() = throw IOException("Single pass")
                override fun skip(n: Long): Long {
                    var remaining = n.coerceAtLeast(0)
                    val buf = ByteArray(8192)
                    while (remaining > 0) {
                        val count = read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                        if (count < 0) break
                        remaining -= count
                    }
                    return n.coerceAtLeast(0) - remaining
                }
            })
            input.transferTo(OutputStream.nullOutputStream())
            ensure(digest.digest().hex() == blob.hash, Code.INTEGRITY) { "SHA-256 failed for ${blob.hash}" }
            result
        }
    }

    fun verify(blob: Blob) = read(blob) { }
    fun bytes(blob: Blob, max: Int): ByteArray {
        ensure(blob.bytes <= max && max >= 0, Code.RESOURCE_LIMIT) { "Use bounded artifact retrieval" }
        return read(blob) { it.readNBytes(blob.bytes.toInt()) }
    }
    fun text(blob: Blob, max: Int = 8 * 1024 * 1024) = bytes(blob, max).decodeToString(throwOnInvalidSequence = true)
    inline fun <reified T> decode(blob: Blob): T = Canonical.parse(text(blob))
    fun copy(blob: Blob, path: Path) {
        read(blob) { input -> Files.newOutputStream(path, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS).use { input.transferTo(it) } }
    }
    fun range(blob: Blob, offset: Long, length: Int): ByteArray {
        ensure(offset in 0..blob.bytes && length in 1..65536) { "Invalid artifact range" }
        return read(blob) { it.skipNBytes(offset); it.readNBytes(length) }
    }

    private fun walk(visitor: (String, Path) -> Unit) {
        Files.newDirectoryStream(workspace.directory("objects")).use { shards ->
            val shardPattern = Regex("[0-9a-f]{2}")
            for (shard in shards) {
                val name = shard.fileName.toString()
                ensure(shardPattern.matches(name) && Files.isDirectory(shard, NOFOLLOW_LINKS), Code.INTEGRITY) { "Unexpected CAS shard" }
                Files.newDirectoryStream(shard).use { entries ->
                    for (file in entries) {
                        val hash = validHash(file.fileName.toString())
                        ensure(hash.startsWith(name) && Files.isRegularFile(file, NOFOLLOW_LINKS), Code.INTEGRITY) { "Invalid object" }
                        workspace.requireSingleLink(file)
                        visitor(hash, file)
                    }
                }
            }
        }
    }

    /** Caller holds the workspace maintenance lock, excluding all in-flight candidates. */
    internal fun collect(live: (String) -> Boolean, dryRun: Boolean): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        walk { hash, path ->
            if (!live(hash)) {
                val n = Files.size(path)
                count++
                bytes += n
                if (!dryRun) {
                    Files.delete(path)
                    occupied.addAndGet(-n)
                }
            }
        }
        return count to bytes
    }
}
