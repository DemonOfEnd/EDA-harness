package eh.execution

import eh.kernel.*
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val MAX_PACKET = 384 * 1024
private const val MAX_CONTENT = 256 * 1024

@Serializable
data class WorkItem(val ticket: String, val backend: String, val version: String, val operation: String,
                    val input: String, val digest: String = sha256(input), val schema: Int = SCHEMA) {
    init {
        validHash(ticket)
        key(backend)
        key(operation)
        ensure(version.length in 1..96 && schema == SCHEMA && input.toByteArray().size in 1..MAX_CONTENT &&
            sha256(input) == digest,Code.INTEGRITY) { "Invalid work item" }
    }
    fun id() = Canonical.hash(this)
}

@Serializable
data class Delivery(val request: String, val content: String, val digest: String = sha256(content),
                    val schema: Int = SCHEMA) {
    init {
        validHash(request)
        ensure(schema == SCHEMA && content.toByteArray().size in 1..MAX_CONTENT && sha256(content) == digest,
            Code.INTEGRITY) { "Invalid worker output" }
    }
}

/** Implementations deliver data only. The caller still applies its own immutable verification policy. */
interface JobTransport {
    fun submit(work: WorkItem): String
    fun result(request: String): Delivery?
    fun cancel(request: String)
    fun cancelled(request: String): Boolean
}

/**
 * Operator-authorized, shared directory transport. Peers authenticate the exact filename and bytes.
 * There is no shell, arbitrary file transfer, network client or access to the controller database.
 */
class FileExchange(directory: Path, keyFile: Path) : JobTransport {
    private val dir: Path
    private val key: SecretKeySpec

    init {
        ensure(Files.isDirectory(directory,NOFOLLOW_LINKS) && Files.isRegularFile(keyFile,NOFOLLOW_LINKS),
            Code.POLICY) { "An existing private exchange directory and key file are required" }
        dir = directory.toRealPath()
        if ("posix" in dir.fileSystem.supportedFileAttributeViews()) {
            val ownerOnly = setOf(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE)
            ensure(Files.getPosixFilePermissions(dir,NOFOLLOW_LINKS) == ownerOnly,Code.POLICY) {
                "Private exchange directory requires mode 0700"
            }
        }
        val secret = keyFile.toRealPath()
        ensure(!secret.startsWith(dir),Code.POLICY) { "Keep the transport key outside the exchange" }
        if ("posix" in secret.fileSystem.supportedFileAttributeViews()) {
            val permissions = Files.getPosixFilePermissions(secret,NOFOLLOW_LINKS)
            val allowed = setOf(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE)
            ensure(PosixFilePermission.OWNER_READ in permissions && permissions.all { it in allowed },Code.POLICY) {
                "Private key permissions must be owner-only"
            }
        }
        val raw = Files.newInputStream(secret,READ,NOFOLLOW_LINKS).use { it.readNBytes(33) }
        try {
            ensure(raw.size == 32,Code.POLICY) { "Expected a 32-byte transport key" }
            key = SecretKeySpec(raw,"HmacSHA256")
        } finally { raw.fill(0) }
    }

    private fun path(id: String, suffix: String): Path {
        val file = dir.resolve("${validHash(id)}.$suffix")
        ensure(Files.isDirectory(dir,NOFOLLOW_LINKS) && !Files.isSymbolicLink(file),Code.POLICY) {
            "Unexpected link in exchange"
        }
        return file
    }

    private fun mac(file: Path, body: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(key)
        update("EH-EXCHANGE/1\n${file.fileName}\n".toByteArray())
        doFinal(body)
    }

    private fun load(file: Path): String? {
        if (Files.notExists(file,NOFOLLOW_LINKS)) return null
        ensure(Files.isRegularFile(file,NOFOLLOW_LINKS),Code.POLICY) { "Unexpected exchange entry" }
        val packet = Files.newInputStream(file,READ,NOFOLLOW_LINKS).use { it.readNBytes(MAX_PACKET+1) }
        ensure(packet.size in 66..MAX_PACKET && packet[64] == 10.toByte(),Code.INTEGRITY) { "Invalid packet framing" }
        val body = packet.copyOfRange(65,packet.size)
        val signature = try { HexFormat.of().parseHex(packet.copyOfRange(0,64).decodeToString()) }
            catch (_: IllegalArgumentException) { fail(Code.INTEGRITY,"Invalid packet tag") }
        ensure(MessageDigest.isEqual(mac(file,body),signature),Code.INTEGRITY) { "Exchange authentication failed" }
        return try { body.decodeToString(throwOnInvalidSequence=true) }
        catch (_: java.nio.charset.CharacterCodingException) { fail(Code.INTEGRITY,"Invalid UTF-8 packet") }
    }

    private fun publish(file: Path, message: String) {
        val data = message.toByteArray()
        ensure(data.size + 65 <= MAX_PACKET,Code.RESOURCE_LIMIT) { "Exchange message too large" }
        val packet = ByteBuffer.wrap((mac(file,data).hex()+"\n").toByteArray() + data)
        val tmp = Files.createTempFile(dir,".partial-",".tmp")
        try {
            FileChannel.open(tmp,WRITE,NOFOLLOW_LINKS).use { channel ->
                while (packet.hasRemaining()) channel.write(packet)
                channel.force(true)
            }
            try {
                Files.createLink(file,tmp)
            } catch (_: FileAlreadyExistsException) {
                ensure(load(file) == message,Code.CONFLICT) { "Another delivery already owns this identifier" }
            } catch (_: UnsupportedOperationException) {
                fail(Code.UNSUPPORTED,"Exchange requires atomic creation of hard links")
            }
            if ("posix" in dir.fileSystem.supportedFileAttributeViews()) FileChannel.open(dir,READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun inventory(): List<String> {
        val ids = mutableListOf<String>()
        val pattern = Regex("[0-9a-f]{64}\\.request")
        Files.newDirectoryStream(dir).use { entries ->
            var count = 0
            for (file in entries) {
                ensure(++count <= 8192,Code.RESOURCE_LIMIT) { "Exchange directory requires operator archival" }
                val name = file.fileName.toString()
                if (pattern.matches(name)) ids += name.substringBefore('.')
            }
        }
        return ids.sorted()
    }

    @Synchronized override fun submit(work: WorkItem): String {
        val id = work.id()
        val file = path(id,"request")
        if (Files.notExists(file,NOFOLLOW_LINKS)) {
            ensure(inventory().size < 1024 && Files.getFileStore(dir).usableSpace >= MAX_PACKET*4L,
                Code.RESOURCE_LIMIT) { "Exchange capacity exhausted" }
        }
        publish(file,Canonical.text(work))
        return id
    }

    override fun cancel(request: String) = publish(path(request,"cancel"),request)
    override fun cancelled(request: String): Boolean {
        val value = load(path(request,"cancel")) ?: return false
        ensure(value == request,Code.INTEGRITY) { "Cancellation identifier mismatch" }
        return true
    }

    override fun result(request: String): Delivery? {
        if (cancelled(request)) fail(Code.CANCELLED,"Delivery cancelled")
        val body = load(path(request,"result")) ?: return null
        val delivery = Canonical.parse<Delivery>(body)
        ensure(delivery.request == request && Canonical.text(delivery) == body,Code.INTEGRITY) { "Reply for another job" }
        return delivery
    }

    /** At most one active worker per identifier. An OS lock is released even after a process crash. */
    fun serveOne(accept: (WorkItem) -> Boolean, solve: (WorkItem, () -> Boolean) -> String): Boolean {
        for (request in inventory()) {
            if (Files.exists(path(request,"result"),NOFOLLOW_LINKS) || cancelled(request)) continue
            FileChannel.open(path(request,"lease"),CREATE,WRITE,NOFOLLOW_LINKS).use { channel ->
                val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (lock != null) lock.use {
                    if (result(request) == null) {
                        val body = load(path(request,"request")) ?: fail(Code.INTEGRITY,"Work item disappeared")
                        val item = Canonical.parse<WorkItem>(body)
                        ensure(item.id() == request && Canonical.text(item) == body,Code.INTEGRITY) { "Work digest mismatch" }
                        ensure(accept(item),Code.POLICY) { "Worker does not allow this job" }
                        val output = solve(item) { cancelled(request) }
                        if (!cancelled(request)) {
                            publish(path(request,"result"),Canonical.text(Delivery(request,output)))
                            return true
                        }
                    }
                }
            }
        }
        return false
    }
}
