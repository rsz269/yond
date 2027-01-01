@file:OptIn(ExperimentalForeignApi::class)

package app.yond.cli

import kotlinx.cinterop.*
import platform.posix.*

class FileException(message: String) : Exception(message)

private fun failure(path: String) = FileException("$path: ${strerror(errno)?.toKString()}")

fun environment(name: String): String? = getenv(name)?.toKString()?.ifEmpty { null }

fun hostName(): String = ByteArray(256).let { name ->
    name.usePinned { gethostname(it.addressOf(0), 255u) }
    name.toKString()
}

fun currentFolder(): String = getcwd(null, 0u)?.let { path -> path.toKString().also { free(path) } } ?: throw failure(".")

/** Without `..` and links, so that it is what others call the same folder. */
fun fullPath(path: String): String = realpath(path, null)?.let { full -> full.toKString().also { free(full) } } ?: throw failure(path)

fun exists(path: String) = access(path, F_OK) == 0

/** Null if there is no such file. */
fun readFile(path: String): String? {
    val file = fopen(path, "re") ?: if (errno == ENOENT) return null else throw failure(path)
    try {
        var content = ByteArray(0)
        val chunk = ByteArray(4096)
        while (true) {
            val count = chunk.usePinned { fread(it.addressOf(0), 1u, chunk.size.convert(), file) }.toInt()
            if (count == 0) break
            content += chunk.copyOf(count)
        }
        if (ferror(file) != 0) throw failure(path)
        return content.decodeToString()
    } finally {
        fclose(file)
    }
}

/** Writes a file only the user can read. It is never there half written. */
fun writePrivateFile(path: String, content: String) {
    makeFolders(path.substringBeforeLast("/"))
    val temporary = "$path.new"
    unlink(temporary)
    val fd = open(temporary, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC, S_IRUSR or S_IWUSR)
    if (fd < 0) throw failure(temporary)
    val bytes = content.encodeToByteArray()
    val written = bytes.usePinned { write(fd, it.addressOf(0), bytes.size.convert()) }
    if (written != bytes.size.toLong() || close(fd) != 0 || rename(temporary, path) != 0) throw failure(path)
}

private fun makeFolders(path: String) {
    if (path.isEmpty() || exists(path)) return
    makeFolders(path.substringBeforeLast("/", ""))
    if (mkdir(path, S_IRWXU.convert()) != 0 && errno != EEXIST) throw failure(path)
}

fun printError(text: String) { fputs("$text\n", stderr) }
