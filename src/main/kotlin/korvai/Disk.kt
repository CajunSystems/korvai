package korvai

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import kotlinx.collections.immutable.toPersistentList

/** What the operations of the prelude's effects `Files` and `Sync` do without a handler. `withFilesInMemory` there has to agree with this. */
class Disk(private val library: Library) {
    /** Gives a `FileResult`, whatever is wrong with a file. It may block, and stops if its thread is interrupted. */
    fun perform(op: String, args: Array<Any?>): Any {
        val name = args[0] as String
        // The one that a problem is about.
        var at = name
        return try {
            val path = Path.of(name)
            val value: Any? = when (op) {
                "fileRead" -> BytesV(cancellable(path) { read(path) })
                "fileWrite" -> cancellable(path) { write(path, args[1] as BytesV, args[2] as Boolean) }
                "fileList" -> Files.newDirectoryStream(path).use { all -> all.map { it.fileName.toString() } }.sorted().toPersistentList()
                "fileStat" -> library.option(info(path)?.let { library.data("FileInfo", if (it.isDirectory) 0L else it.size(), it.isDirectory) })
                "folderCreate" -> create(path)
                "fileDelete" -> Files.delete(path)
                "fileMove" -> {
                    // A move says nothing of which one it is about.
                    if (!Files.exists(path, NOFOLLOW_LINKS)) throw NoSuchFileException(name)
                    at = args[1] as String
                    move(path, Path.of(at))
                }
                "fileSync" -> sync(path)
                else -> error("no operation $op of files")
            }
            library.data("FileOk", value)
        } catch (e: DirectoryIteratorException) {
            failed(at, e.cause!!)
        } catch (e: IOException) {
            failed(at, e)
        } catch (e: InvalidPathException) {
            failed(at, e)
        } catch (_: OutOfMemoryError) {
            // All of it was for this file, so there is room again.
            failed(at, IOException("it does not fit into the memory"))
        } catch (e: SecurityException) {
            failed(at, e)
        }
    }

    /**
     * To open a pipe waits for whoever has its other end, and an interrupt does not end that. So another thread does it, which is left
     * behind then. A virtual one would keep others from running.
     */
    private fun <T> cancellable(path: Path, work: () -> T): T {
        if (!Files.exists(path) || Files.isRegularFile(path) || Files.isDirectory(path)) return work()
        val task = FutureTask(work)
        val thread = Thread.ofPlatform().daemon().name("korvai-pipe").start(task)
        try {
            return task.get()
        } catch (e: ExecutionException) {
            throw e.cause!!
        } catch (e: InterruptedException) {
            thread.interrupt()
            throw InterruptedIOException()
        }
    }

    private fun read(path: Path): ByteArray {
        if (Files.isDirectory(path)) throw FileAlreadyExistsException(path.toString())
        if (Files.size(path) > MAX_SIZE) throw IOException("it is longer than 2 GB")
        return Files.readAllBytes(path)
    }

    private fun write(path: Path, bytes: BytesV, append: Boolean) {
        if (Files.isDirectory(path)) throw FileAlreadyExistsException(path.toString())
        val how = if (append) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING
        Files.newByteChannel(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, how).use { out ->
            val rest = bytes.buffer()
            while (rest.hasRemaining()) out.write(rest)
        }
    }

    /** Waits until what is in a file is on the disk, or which names are in a folder. */
    private fun sync(path: Path) {
        if (Files.isDirectory(path)) {
            // Windows opens no folder for this.
            if (File.separatorChar != '\\') FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
            return
        }
        // To open a pipe would wait for its other end, and nothing of it is on a disk.
        if (Files.exists(path) && !Files.isRegularFile(path)) throw IOException("it is no file on a disk")
        // Windows wants a file that can be written. Elsewhere it may be one that can only be read by now.
        val file = try {
            FileChannel.open(path, StandardOpenOption.WRITE)
        } catch (_: AccessDeniedException) {
            FileChannel.open(path, StandardOpenOption.READ)
        }
        file.use { it.force(true) }
    }

    /** Null if nothing is there. */
    private fun info(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java)
    } catch (e: AccessDeniedException) {
        throw e
    } catch (e: IOException) {
        // Below a file there is nothing either.
        if (e is NoSuchFileException || belowFile(path)) null else throw e
    }

    /** One by one, as `Files.createDirectories` leaves out those before a `..`. */
    private fun create(path: Path) {
        var folder = path.root ?: Path.of("")
        for (name in path) {
            folder = folder.resolve(name)
            if (Files.isDirectory(folder)) continue
            try {
                Files.createDirectory(folder)
            } catch (e: FileAlreadyExistsException) {
                // Somebody else may have made it just now.
                if (!Files.isDirectory(folder)) throw e
            }
        }
    }

    /** In one step for all others that look. A folder at [to] stays, as it does on some systems only if there is something in it. */
    private fun move(from: Path, to: Path) {
        if (Files.isDirectory(to) && !Files.isSameFile(from, to)) throw FileAlreadyExistsException(to.toString())
        if (Files.isDirectory(from) && Files.isRegularFile(to)) throw FileAlreadyExistsException(to.toString())
        Files.move(from, to, ATOMIC_MOVE)
    }

    private fun belowFile(path: Path) = generateSequence(path.toAbsolutePath().parent) { it.parent }.any { Files.exists(it) && !Files.isDirectory(it) }

    private fun failed(at: String, e: Exception): DataV {
        val problem = when (e) {
            // Systems differ in what they say of a path that goes on below a file.
            is NoSuchFileException -> library.data(if (belowFile(Path.of(at))) "WrongKind" else "Missing")
            is AccessDeniedException -> library.data("NoAccess")
            is SecurityException -> library.data("NoAccess")
            is DirectoryNotEmptyException -> library.data("NotEmpty")
            // One that is no folder is where a folder should be, or the other way round.
            is FileAlreadyExistsException, is NotDirectoryException -> library.data("WrongKind")
            is InvalidPathException -> library.data("OtherProblem", e.reason)
            else -> if (belowFile(Path.of(at))) library.data("WrongKind")
            else library.data("OtherProblem", ((e as? java.nio.file.FileSystemException)?.reason ?: e.message) ?: e.toString())
        }
        return library.data("FileFailed", library.data("FileError", at, problem))
    }

    private companion object {
        /** An array of the JVM can be a little shorter than the largest Int. */
        const val MAX_SIZE = Int.MAX_VALUE - 8L
    }
}
