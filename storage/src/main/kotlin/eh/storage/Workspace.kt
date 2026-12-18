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
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } else Files.createDirectories(path)
        path.toRealPath()
    }
    private val linkCounts = "unix" in root.fileSystem.supportedFileAttributeViews()
    private val lease = FileChannel.open(stateFile("owner.lock"), CREATE, WRITE, NOFOLLOW_LINKS)
    val objects: Path
    val staging: Path
    val scratch: Path
    val inbox: Path
    val outbox: Path

    init {
        try {
            val lock = try { lease.tryLock() } catch (_: OverlappingFileLockException) { null }
            ensure(lock != null, Code.BUSY) { "Another process owns this workspace" }
            objects = directory("objects")
            staging = directory("staging")
            scratch = directory("runs")
            inbox = directory("imports")
            outbox = directory("exports")
        } catch (e: Throwable) {
            lease.close()
            throw e
        }
    }

    internal fun requireSingleLink(file: Path) {
        if (linkCounts) ensure((Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS) as Number).toLong() == 1L,
            Code.POLICY) { "Multiple hard links to a workspace file" }
    }

    internal fun stateFile(relative: String): Path = inside(relative).also { file ->
        if (Files.exists(file, NOFOLLOW_LINKS)) {
            ensure(Files.isRegularFile(file, NOFOLLOW_LINKS), Code.POLICY) { "Expected a normal state file" }
            requireSingleLink(file)
        }
    }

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
        requireSingleLink(path)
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
