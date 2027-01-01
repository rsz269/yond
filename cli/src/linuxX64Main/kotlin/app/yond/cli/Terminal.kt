@file:OptIn(ExperimentalForeignApi::class)

package app.yond.cli

import kotlinx.cinterop.*
import platform.posix.*

/** The terminal we run in, passing every key on to us from [open] to [close]. */
class Terminal {
    data class Size(val width: Int, val height: Int)

    private val original = nativeHeap.alloc<termios>()

    fun open() {
        tcgetattr(STDIN_FILENO, original.ptr)
        memScoped {
            val raw = alloc<termios>()
            tcgetattr(STDIN_FILENO, raw.ptr)
            cfmakeraw(raw.ptr)
            tcsetattr(STDIN_FILENO, TCSAFLUSH, raw.ptr)
        }
        write("\u001b[?2004h") // mark what is pasted
    }

    fun close() {
        write("\u001b[?2004l\u001b[?25h")
        tcsetattr(STDIN_FILENO, TCSAFLUSH, original.ptr)
    }

    fun size(): Size = memScoped {
        val size = alloc<winsize>()
        val known = ioctl(STDOUT_FILENO, TIOCGWINSZ.convert(), size.ptr) == 0 && size.ws_col > 0u
        if (known) Size(maxOf(20, size.ws_col.toInt()), maxOf(5, size.ws_row.toInt())) else Size(80, 24)
    }

    /** Waits for input. Empty if there is none in time; null when there will be no more. */
    fun read(timeoutMs: Int): ByteArray? = memScoped {
        val input = alloc<pollfd> {
            fd = STDIN_FILENO
            events = POLLIN.convert()
        }
        if (poll(input.ptr, 1u, timeoutMs) <= 0) return ByteArray(0)
        val buffer = ByteArray(4096)
        val count = buffer.usePinned { read(STDIN_FILENO, it.addressOf(0), buffer.size.convert()) }.toInt()
        if (count > 0) buffer.copyOf(count) else if (count < 0 && errno == EINTR) ByteArray(0) else null
    }

    fun write(text: String) {
        if (text.isEmpty()) return
        val bytes = text.encodeToByteArray()
        bytes.usePinned {
            var done = 0
            while (done < bytes.size) {
                val count = write(STDOUT_FILENO, it.addressOf(done), (bytes.size - done).convert())
                if (count > 0) done += count.toInt() else if (errno != EINTR) return
            }
        }
    }

    companion object {
        fun isPresent() = isatty(STDIN_FILENO) == 1 && isatty(STDOUT_FILENO) == 1
    }
}
