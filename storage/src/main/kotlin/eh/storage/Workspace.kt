package eh.storage

import eh.kernel.*
import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

/** Single trusted root supplied at startup. No client-supplied absolute paths are accepted. */
class Workspace(directory: Path) : Closeable {
    val root: Path = directory.toAbsolutePath().normalize().let { path ->
        ensure(!Files.isSymbolicLink(path), Code.POLICY) { "Workspace root must not be a symlink" }
        Files.createDirectories(path).toRealPath()
    }
    private val lease = FileChannel.open(inside("owner.lock"), CREATE, WRITE, NOFOLLOW_LINKS)
    init {
        val lock = try { lease.tryLock() } catch (_: OverlappingFileLockException) { null }
        if (lock == null) {
            lease.close()
            fail(Code.BUSY, "Another process owns this workspace")
        }
    }

    val objects = directory("objects")
    val staging = directory("staging")
    val scratch = directory("runs")
    val inbox = directory("imports")
    val outbox = directory("exports")

    fun inside(relative: String): Path {
        ensure(relative.isNotBlank() && relative.length <= 384 && '\\' !in relative && ':' !in relative &&
            relative.split('/').all { it.matches(Regex("[A-Za-z0-9._-]{1,128}")) && it != "." && it != ".." },
            Code.POLICY) { "Illegal workspace path" }
        var result = root
        for (part in relative.split('/')) {
            result = result.resolve(part)
            ensure(!Files.isSymbolicLink(result), Code.POLICY) { "Workspace link refused" }
        }
        ensure(result.startsWith(root), Code.POLICY) { "Outside workspace" }
        return result
    }

    fun directory(relative: String): Path {
        val path = inside(relative)
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } catch (_: UnsupportedOperationException) {
                Files.createDirectory(path)
            } catch (_: FileAlreadyExistsException) { /* Another writer created the shard. */ }
        }
        ensure(Files.isDirectory(path, NOFOLLOW_LINKS), Code.POLICY) { "Expected workspace directory" }
        return path
    }

    fun importBytes(name: String, limit: Int): ByteArray {
        val path = inside("imports/${key(name)}")
        ensure(Files.isRegularFile(path, NOFOLLOW_LINKS), Code.NOT_FOUND) { "Missing import file" }
        return Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { input ->
            input.readNBytes(limit + 1).also {
                ensure(it.size <= limit, Code.RESOURCE_LIMIT) { "Import too large" }
            }
        }
    }

    fun export(name: String, write: (Path) -> Unit): Path {
        val dest = inside("exports/${key(name)}")
        val tmp = Files.createTempFile(directory("staging"), "export-", ".tmp")
        try {
            write(tmp)
            try {
                Files.createLink(dest, tmp)
            } catch (_: FileAlreadyExistsException) {
                fail(Code.CONFLICT, "Export already exists")
            } catch (_: UnsupportedOperationException) {
                fail(Code.UNSUPPORTED, "Atomic no-overwrite publication needs hard links on this filesystem")
            }
            return dest
        } finally { Files.deleteIfExists(tmp) }
    }

    fun <T> transient(block: (Path) -> T): T {
        val dir = Files.createTempDirectory(directory("runs"), "run-")
        try { return block(dir) } finally { removeRun(dir) }
    }

    internal fun cleanInterrupted() {
        Files.newDirectoryStream(directory("runs"), "run-*").use { it.forEach(::removeRun) }
        Files.newDirectoryStream(directory("staging"), "*.tmp").use { files ->
            files.filter { it.fileName.toString().startsWith("put-") || it.fileName.toString().startsWith("export-") }
                .forEach { Files.deleteIfExists(it) }
        }
    }

    private fun removeRun(dir: Path) {
        ensure(dir.parent == scratch && dir.fileName.toString().startsWith("run-"), Code.POLICY) { "Invalid run" }
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    override fun close() = lease.close()
}
